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
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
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

    // ABI v5 (optional)
    private val debugLiveBufAllocsH = optional("gamanga_archive_debug_live_buf_allocs", FunctionDescriptor.of(ValueLayout.JAVA_LONG))
    private val imageProbeH = optional(
        "gamanga_archive_image_probe",
        FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG),
    )
    private val imageCompactCoverH = optional(
        "gamanga_archive_image_compact_cover",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
        ),
    )
    private val descBytesJsonOut = FunctionDescriptor.of(
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_LONG,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
    )
    private val imageDecodeTilesH = optional("gamanga_archive_image_decode_tiles", descBytesJsonOut)
    private val imageDescrambleToRgbaH = optional("gamanga_archive_image_descramble_to_rgba", descBytesJsonOut)

    // ABI v6 (optional)
    private val parsePropfindH = optional(
        "gamanga_archive_parse_propfind",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS,
        ),
    )
    private val remoteZipListH = optional(
        "gamanga_archive_remote_zip_list",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
        ),
    )
    private val remoteZipReadH = optional(
        "gamanga_archive_remote_zip_read",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
        ),
    )
    private val remotePdfInspectH = optional(
        "gamanga_archive_remote_pdf_inspect",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
        ),
    )
    private val remotePdfRenderRgbaH = optional(
        "gamanga_archive_remote_pdf_render_rgba",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
        ),
    )
    private val remoteEvictH = optional("gamanga_archive_remote_evict", descStrToInt)
    private val scanTreeH = optional("gamanga_archive_scan_tree", descStrToPtr)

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

    val hasImagePipelineSymbols: Boolean
        get() = imageProbeH != null &&
            imageCompactCoverH != null &&
            imageDecodeTilesH != null &&
            imageDescrambleToRgbaH != null

    val hasWebDavSymbols: Boolean
        get() = parsePropfindH != null

    val hasRemoteArchiveSymbols: Boolean
        get() = remoteZipListH != null &&
            remoteZipReadH != null &&
            remotePdfInspectH != null &&
            remotePdfRenderRgbaH != null &&
            remoteEvictH != null

    val hasScannerSymbols: Boolean
        get() = scanTreeH != null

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

    fun debugLiveBufAllocs(): Long {
        val h = debugLiveBufAllocsH ?: return 0L
        return h.invokeExact() as Long
    }

    fun imageProbe(inSeg: MemorySegment, inLen: Long): MemorySegment {
        val h = imageProbeH ?: return MemorySegment.NULL
        return h.invokeExact(inSeg, inLen) as MemorySegment
    }

    fun imageCompactCover(
        inSeg: MemorySegment,
        inLen: Long,
        maxSide: Int,
        quality: Int,
        passThroughMaxBytes: Long,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment {
        val h = imageCompactCoverH ?: return MemorySegment.NULL
        return h.invokeExact(inSeg, inLen, maxSide, quality, passThroughMaxBytes, outPtrCell, outLenCell, outCapCell) as MemorySegment
    }

    fun imageDecodeTiles(
        arena: Arena,
        inSeg: MemorySegment,
        inLen: Long,
        specJson: String,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment {
        val h = imageDecodeTilesH ?: return MemorySegment.NULL
        return h.invokeExact(
            inSeg,
            inLen,
            Win32FfmInterop.allocUtf8CString(arena, specJson),
            outPtrCell,
            outLenCell,
            outCapCell,
        ) as MemorySegment
    }

    fun imageDescrambleToRgba(
        arena: Arena,
        inSeg: MemorySegment,
        inLen: Long,
        opsJson: String,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment {
        val h = imageDescrambleToRgbaH ?: return MemorySegment.NULL
        return h.invokeExact(
            inSeg,
            inLen,
            Win32FfmInterop.allocUtf8CString(arena, opsJson),
            outPtrCell,
            outLenCell,
            outCapCell,
        ) as MemorySegment
    }

    fun parsePropfind(xmlSeg: MemorySegment, xmlLen: Long, reqUrlSeg: MemorySegment): MemorySegment {
        val h = parsePropfindH ?: return MemorySegment.NULL
        return h.invokeExact(xmlSeg, xmlLen, reqUrlSeg) as MemorySegment
    }

    fun remoteZipList(
        arena: Arena,
        sessionKey: String,
        totalLen: Long,
        cbStub: MemorySegment,
    ): MemorySegment {
        val h = remoteZipListH ?: return MemorySegment.NULL
        return h.invokeExact(
            Win32FfmInterop.allocUtf8CString(arena, sessionKey),
            totalLen,
            cbStub,
            MemorySegment.NULL,
        ) as MemorySegment
    }

    fun remoteZipRead(
        arena: Arena,
        sessionKey: String,
        totalLen: Long,
        entryName: String,
        cbStub: MemorySegment,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment {
        val h = remoteZipReadH ?: return MemorySegment.NULL
        return h.invokeExact(
            Win32FfmInterop.allocUtf8CString(arena, sessionKey),
            totalLen,
            Win32FfmInterop.allocUtf8CString(arena, entryName),
            cbStub,
            MemorySegment.NULL,
            outPtrCell,
            outLenCell,
            outCapCell,
        ) as MemorySegment
    }

    fun remotePdfInspect(
        arena: Arena,
        sessionKey: String,
        totalLen: Long,
        cbStub: MemorySegment,
    ): MemorySegment {
        val h = remotePdfInspectH ?: return MemorySegment.NULL
        return h.invokeExact(
            Win32FfmInterop.allocUtf8CString(arena, sessionKey),
            totalLen,
            cbStub,
            MemorySegment.NULL,
        ) as MemorySegment
    }

    fun remotePdfRenderRgba(
        arena: Arena,
        sessionKey: String,
        totalLen: Long,
        pageIndex: Int,
        maxSidePx: Int,
        cbStub: MemorySegment,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment {
        val h = remotePdfRenderRgbaH ?: return MemorySegment.NULL
        return h.invokeExact(
            Win32FfmInterop.allocUtf8CString(arena, sessionKey),
            totalLen,
            pageIndex,
            maxSidePx,
            cbStub,
            MemorySegment.NULL,
            outPtrCell,
            outLenCell,
            outCapCell,
        ) as MemorySegment
    }

    fun remoteEvict(sessionKey: String): Int {
        val h = remoteEvictH ?: return -1
        return Arena.ofConfined().use { arena ->
            h.invokeExact(Win32FfmInterop.allocUtf8CString(arena, sessionKey)) as Int
        }
    }

    fun scanTree(reqJson: String): MemorySegment = callStrToPtr(scanTreeH, reqJson)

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

internal data class NativeImageProbeResult(
    val width: Int,
    val height: Int,
    val format: String,
    val orientation: Int,
)

internal sealed interface NativeCoverCompactResult {
    data object Passthrough : NativeCoverCompactResult
    class Encoded(val jpegBytes: ByteArray, val width: Int, val height: Int) : NativeCoverCompactResult
}

internal data class NativeTileMeta(
    val width: Int,
    val height: Int,
    val byteOffset: Int,
    val byteLen: Int,
)

internal class NativeTiledImageResult(
    val origWidth: Int,
    val origHeight: Int,
    val cappedByBudget: Boolean,
    val needsVerticalTileRecheck: Boolean,
    val tiles: List<NativeTileMeta>,
    val packedRgba: ByteArray,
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

internal data class NativeWebDavResource(
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModified: String,
    val etag: String?,
)

internal sealed interface NativePropfindResult {
    data class Ok(val resources: List<NativeWebDavResource>) : NativePropfindResult
    data class Rejected(val error: String) : NativePropfindResult
    data object Unavailable : NativePropfindResult
}

internal data class NativeScannedEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val isArchive: Boolean,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val fingerprint: String?,
)

internal data class NativeScanTreeResult(
    val fingerprint: String?,
    val entries: List<NativeScannedEntry>?,
    val threadsUsed: Int,
)

/**
 * Single-call Range fetcher bridged to native `RangeReadCallback`.
 * Returns bytes for `[offset, offset + len)` (length may be shorter at EOF), or throws on failure.
 */
internal fun interface NativeRangeFetcher {
    fun fetch(offset: Long, length: Long): ByteArray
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
    private const val MAX_SUPPORTED_ABI_VERSION = 6
    private const val MAX_RENDER_DIM = 16384
    private const val MAX_WEBTOON_HEIGHT = 65536
    private const val MAX_NATIVE_ENTRY_BYTES = 128L * 1024L * 1024L
    private const val MAX_NATIVE_RGBA_BYTES = 512L * 1024L * 1024L
    // CONSTRAINT: Aligns with image_pipeline::MAX_DECODED_RGBA_BYTES (256 MiB) in Rust.
    private const val MAX_PIPELINE_RGBA_BYTES = 256L * 1024L * 1024L
    private const val MAX_PROPFIND_XML_BYTES = 16L * 1024L * 1024L
    private const val NATIVE_ARCHIVE_IDLE_TTL_MS = 15_000L

    private val RANGE_CB_DESC: FunctionDescriptor = FunctionDescriptor.of(
        ValueLayout.JAVA_LONG,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_LONG,
        ValueLayout.JAVA_LONG,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_LONG,
    )

    private val RANGE_UPCALL_TARGET: MethodHandle by lazy {
        MethodHandles.lookup().findStatic(
            NativeArchiveBridge::class.java,
            "rangeUpcallTrampoline",
            MethodType.methodType(
                Long::class.javaPrimitiveType,
                NativeRangeFetcher::class.java,
                MemorySegment::class.java,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                MemorySegment::class.java,
                Long::class.javaPrimitiveType,
            ),
        )
    }

    @JvmStatic
    @Suppress("UNUSED_PARAMETER")
    private fun rangeUpcallTrampoline(
        fetcher: NativeRangeFetcher,
        ctx: MemorySegment,
        offset: Long,
        len: Long,
        outBuf: MemorySegment,
        outCap: Long,
    ): Long {
        if (offset < 0L || len < 0L || outCap < 0L) return -1L
        if (len == 0L || outCap == 0L) return 0L
        if (outBuf == MemorySegment.NULL) return -1L
        return try {
            val reqLen = minOf(len, outCap)
            val data = fetcher.fetch(offset, reqLen)
            if (data.isEmpty()) return 0L
            val toCopy = minOf(data.size.toLong(), outCap)
            outBuf.reinterpret(outCap).copyFrom(MemorySegment.ofArray(data).asSlice(0L, toCopy))
            toCopy
        } catch (_: Throwable) {
            // CONSTRAINT: Never let a JVM exception unwind across a Panama FFM upcall frame.
            -1L
        }
    }

    private fun allocateRangeStub(arena: Arena, fetcher: NativeRangeFetcher): MemorySegment {
        val bound = RANGE_UPCALL_TARGET.bindTo(fetcher)
        return Linker.nativeLinker().upcallStub(bound, RANGE_CB_DESC, arena)
    }

    private data class LoadedArchiveState(
        val lib: GamangaArchiveCoreFfm,
        val abiVersion: Int,
        val pdfiumReady: Boolean,
        val pdfBackendStatus: NativePdfBackendStatus,
        val archiveReady: Boolean,
        val winInteropReady: Boolean,
        val packAndImageReady: Boolean,
        val imagePipelineReady: Boolean,
        val webDavReady: Boolean,
        val remoteArchiveReady: Boolean,
        val scannerReady: Boolean,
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
    @Volatile private var lastLoadError: String? = null
    @Volatile private var loadedDllPath: String? = null

    data class DiagnosticSnapshot(
        val loaded: Boolean,
        val loadAttempted: Boolean,
        val abiVersion: Int?,
        val pdfBackendStatus: NativePdfBackendStatus,
        val archiveReady: Boolean,
        val winInteropReady: Boolean,
        val packAndImageReady: Boolean,
        val dllPath: String?,
        val lastError: String?,
    )

    /** 零副作用只读状态快照（不触发 native DLL 加载）。 */
    fun diagnosticStatus(): DiagnosticSnapshot {
        val state = loadedState
        return DiagnosticSnapshot(
            loaded = state != null,
            loadAttempted = loadAttempted,
            abiVersion = state?.abiVersion,
            pdfBackendStatus = pdfBackendStatus(),
            archiveReady = state?.archiveReady == true,
            winInteropReady = state?.winInteropReady == true,
            packAndImageReady = state?.packAndImageReady == true,
            dllPath = loadedDllPath,
            lastError = lastLoadError,
        )
    }

    fun pdfBackendStatus(): NativePdfBackendStatus {
        val state = loadedState
        if (state != null) return state.pdfBackendStatus
        return if (loadAttempted) NativePdfBackendStatus.PDFBOX_CORE_MISSING else NativePdfBackendStatus.UNLOADED
    }

    fun isPdfiumReady(): Boolean = loadedState?.pdfiumReady == true

    fun candidateBinDirs(): List<File> = buildList {
        System.getProperty("gamanga.archiveCoreDir")
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !it.startsWith("\\\\") && !it.startsWith("//") }
            ?.let { raw ->
                val f = File(raw)
                if (f.isAbsolute && f.isDirectory) add(f)
            }
        add(File(PluginPaths.rootDir(), "archive/bin"))
        add(File(PluginPaths.rootDir(), "translate/bin"))
        // CONSTRAINT: Probe workspace sidecar output only when running inside a repository checkout.
        val userDir = File(System.getProperty("user.dir") ?: ".")
        if (listOf("gradlew.bat", "gradlew", "../gradlew.bat", "../gradlew").any { File(userDir, it).isFile }) {
            add(File(userDir, "sidecar/target/release"))
            add(File(userDir, "../sidecar/target/release"))
        }
    }.map { runCatching { it.canonicalFile }.getOrDefault(it.absoluteFile) }
        .distinctBy { it.absolutePath }

    private fun ensureLoaded(binDirs: List<File> = candidateBinDirs()): LoadedArchiveState? {
        loadedState?.let { return it }
        if (loadAttempted) return null
        PluginPaths.awaitBundledSeedReady(timeoutMs = 2000L)
        synchronized(loadLock) {
            loadedState?.let { return it }
            if (loadAttempted) return null

            val resolvedDir = binDirs.firstOrNull { dir ->
                File(dir, "gamanga_archive_core.dll").isFile
            }
            if (resolvedDir == null) {
                lastLoadError = "未找到 gamanga_archive_core.dll"
                if (PluginPaths.isBundledSeedComplete()) {
                    loadAttempted = true
                }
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
                    val imagePipelineReady = abi >= 5 && lib.hasImagePipelineSymbols
                    val webDavReady = abi >= 6 && lib.hasWebDavSymbols
                    val remoteArchiveReady = abi >= 6 && lib.hasRemoteArchiveSymbols
                    val scannerReady = abi >= 6 && lib.hasScannerSymbols
                    val state = LoadedArchiveState(
                        lib = lib,
                        abiVersion = abi,
                        pdfiumReady = pdfiumReady,
                        pdfBackendStatus = pdfBackendStatus,
                        archiveReady = archiveReady,
                        winInteropReady = winInteropReady,
                        packAndImageReady = packAndImageReady,
                        imagePipelineReady = imagePipelineReady,
                        webDavReady = webDavReady,
                        remoteArchiveReady = remoteArchiveReady,
                        scannerReady = scannerReady,
                    )
                    loadedState = state
                    loadedDllPath = coreDll.absolutePath
                    lastLoadError = null
                    AppLog.i("ArchiveCore", "已加载原生归档引擎（Panama FFM，ABI v$abi，pdfBackend=$pdfBackendStatus，archive=$archiveReady，winInterop=$winInteropReady，packAndImage=$packAndImageReady，imagePipeline=$imagePipelineReady，webDav=$webDavReady，remoteArchive=$remoteArchiveReady，scanner=$scannerReady）")
                    state
                }
            } catch (t: Throwable) {
                lastLoadError = t.message ?: t.javaClass.simpleName
                AppLog.w("ArchiveCore", "原生归档引擎加载失败，将自动回退至 JVM 后端：$lastLoadError")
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

    private fun validateRgbaDimensionsAndBounds(
        width: Int,
        height: Int,
        outPtr: MemorySegment,
        outLen: Long,
        outCap: Long,
        reserveHeaderBytes: Long = 0L,
    ): Boolean {
        if (width !in 1..MAX_RENDER_DIM || height !in 1..MAX_RENDER_DIM) return false
        val expectedBytes = Math.multiplyExact(Math.multiplyExact(width.toLong(), height.toLong()), 4L)
        return outPtr != MemorySegment.NULL &&
            outLen == expectedBytes &&
            outLen <= outCap &&
            outLen <= MAX_NATIVE_RGBA_BYTES &&
            outLen <= Int.MAX_VALUE.toLong() - reserveHeaderBytes
    }

    /** 使用原生 PDFium 渲染 PDF 单页并封装为零解码 GRGB Raw RGBA 字节载荷。 */
    fun renderPdfPageGrgb(path: Path, pageIndex: Int, maxSidePx: Int): ByteArray? {
        if (pageIndex < 0) return null
        val state = ensureLoaded() ?: return null
        if (!state.pdfiumReady) return null
        val lib = state.lib
        val norm = path.toAbsolutePath().normalize().toString()
        val parsed = Arena.ofConfined().use { arena ->
            withTrackedOutBuf(
                arena = arena,
                lib = lib,
                invoke = { outPtrCell, outLenCell, outCapCell ->
                    try {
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
                },
                onResult = { respPtr, outPtr, outLen, outCap ->
                    try {
                        if (respPtr == MemorySegment.NULL) return@withTrackedOutBuf null
                        val rawJson = Win32FfmInterop.readCStringUtf8(respPtr)
                        val root = json.parseToJsonElement(rawJson).jsonObject
                        if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                            AppLog.w("ArchiveCore", "原生 PDF 渲染失败：${sanitizeNativeError(root["error"]?.jsonPrimitive?.contentOrNull)}")
                            return@withTrackedOutBuf null
                        }
                        val width = root["width"]?.jsonPrimitive?.intOrNull ?: 0
                        val height = root["height"]?.jsonPrimitive?.intOrNull ?: 0
                        if (!validateRgbaDimensionsAndBounds(width, height, outPtr, outLen, outCap, reserveHeaderBytes = 16L)) {
                            return@withTrackedOutBuf null
                        }
                        encodeGrgbRawRgba(Win32FfmInterop.readNativeBytes(outPtr, outLen), width, height)
                    } catch (t: Throwable) {
                        AppLog.w("ArchiveCore", "PDFium 渲染失败，自动回退 PDFBox：${t.message}")
                        null
                    }
                },
            )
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

    private inline fun <T> withTrackedOutBuf(
        arena: Arena,
        lib: GamangaArchiveCoreFfm,
        zeroizeOutput: Boolean = false,
        afterInvoke: (MemorySegment) -> Unit = {},
        invoke: (outPtrCell: MemorySegment, outLenCell: MemorySegment, outCapCell: MemorySegment) -> MemorySegment,
        onResult: (respPtr: MemorySegment, outPtr: MemorySegment, outLen: Long, outCap: Long) -> T,
    ): T {
        val outPtrCell = arena.allocate(ValueLayout.ADDRESS)
        val outLenCell = arena.allocate(ValueLayout.JAVA_LONG)
        val outCapCell = arena.allocate(ValueLayout.JAVA_LONG)
        outPtrCell.set(ValueLayout.ADDRESS, 0L, MemorySegment.NULL)
        outLenCell.set(ValueLayout.JAVA_LONG, 0L, 0L)
        outCapCell.set(ValueLayout.JAVA_LONG, 0L, 0L)
        val respPtr = invoke(outPtrCell, outLenCell, outCapCell)
        afterInvoke(respPtr)
        val outPtr = outPtrCell.get(ValueLayout.ADDRESS, 0L)
        val outLen = outLenCell.get(ValueLayout.JAVA_LONG, 0L)
        val outCap = outCapCell.get(ValueLayout.JAVA_LONG, 0L)
        return try {
            onResult(respPtr, outPtr, outLen, outCap)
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
            withTrackedOutBuf(
                arena = arena,
                lib = lib,
                afterInvoke = { respPtr ->
                    if (touchIdleTimer && respPtr != MemorySegment.NULL) touchNativeZipIdleTimer(path)
                },
                invoke = { outPtrCell, outLenCell, outCapCell ->
                    try {
                        invoke(lib, arena, norm, key, outPtrCell, outLenCell, outCapCell)
                    } catch (t: Throwable) {
                        AppLog.w("ArchiveCore", "原生归档读取调用异常，自动回退 JVM：${t.message}")
                        MemorySegment.NULL
                    }
                },
                onResult = { respPtr, outPtr, outLen, outCap ->
                    try {
                        if (respPtr == MemorySegment.NULL) return@withTrackedOutBuf NativeOptionalReadResult.Unavailable
                        val rawJson = Win32FfmInterop.readCStringUtf8(respPtr)
                        // CONSTRAINT: Validate JSON status and buffer bounds (outLen <= outCap <= budget)
                        // BEFORE copying native bytes into JVM heap.
                        val root = json.parseToJsonElement(rawJson).jsonObject
                        val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
                        if (!ok) {
                            val rejectedLimit = root["rejected_limit"]?.jsonPrimitive?.booleanOrNull ?: false
                            return@withTrackedOutBuf if (rejectedLimit) {
                                NativeOptionalReadResult.RejectedLimit
                            } else {
                                NativeOptionalReadResult.Unavailable
                            }
                        }
                        val found = root["found"]?.jsonPrimitive?.booleanOrNull ?: false
                        if (!found) return@withTrackedOutBuf NativeOptionalReadResult.NotFound
                        val expectedLen = root["byte_len"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: -1L
                        if (expectedLen < 0L || expectedLen > MAX_NATIVE_ENTRY_BYTES || expectedLen > Int.MAX_VALUE.toLong()) {
                            return@withTrackedOutBuf NativeOptionalReadResult.Unavailable
                        }
                        if (expectedLen == 0L) {
                            return@withTrackedOutBuf NativeOptionalReadResult.Found(ByteArray(0))
                        }
                        if (outPtr == MemorySegment.NULL || outLen != expectedLen || outLen > outCap) {
                            return@withTrackedOutBuf NativeOptionalReadResult.Unavailable
                        }
                        NativeOptionalReadResult.Found(Win32FfmInterop.readNativeBytes(outPtr, outLen))
                    } catch (t: Throwable) {
                        AppLog.w("ArchiveCore", "原生归档读取响应解析异常，自动回退 JVM：${t.message}")
                        NativeOptionalReadResult.Unavailable
                    }
                },
            )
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
            try {
                withTrackedOutBuf(
                    arena = arena,
                    lib = lib,
                    zeroizeOutput = zeroizeOutput,
                    invoke = { outPtrCell, outLenCell, outCapCell ->
                        try {
                            invoke(lib, inSeg, input.size.toLong(), outPtrCell, outLenCell, outCapCell)
                        } catch (_: Throwable) {
                            MemorySegment.NULL
                        }
                    },
                    onResult = { respPtr, outPtr, outLen, outCap ->
                        try {
                            if (respPtr == MemorySegment.NULL) return@withTrackedOutBuf NativeDpapiResult.Unavailable
                            val rawJson = Win32FfmInterop.readCStringUtf8(respPtr)
                            val root = json.parseToJsonElement(rawJson).jsonObject
                            val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
                            if (!ok) {
                                return@withTrackedOutBuf NativeDpapiResult.Failed(root["error"]?.jsonPrimitive?.contentOrNull)
                            }
                            val expectedLen = root["byte_len"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: -1L
                            if (expectedLen < 0L || expectedLen > MAX_NATIVE_ENTRY_BYTES || expectedLen > Int.MAX_VALUE.toLong()) {
                                return@withTrackedOutBuf NativeDpapiResult.Failed("Invalid DPAPI output length")
                            }
                            val bytes = when {
                                expectedLen == 0L -> ByteArray(0)
                                outPtr == MemorySegment.NULL || outLen != expectedLen || outLen > outCap ->
                                    return@withTrackedOutBuf NativeDpapiResult.Failed("Invalid DPAPI output buffer bounds")
                                else -> Win32FfmInterop.readNativeBytes(outPtr, outLen)
                            }
                            NativeDpapiResult.Success(bytes)
                        } catch (t: Throwable) {
                            AppLog.w("ArchiveCore", "原生 DPAPI 桥接异常，自动回退 FFM Crypt32：${t.message}")
                            NativeDpapiResult.Unavailable
                        }
                    },
                )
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

    /** 检测字节流是否为 AVIF（ISOBMFF `ftyp` 盒子且主品牌或兼容品牌包含 `avif` / `avis`）。 */
    internal fun isAvifBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        if (bytes[4] != 'f'.code.toByte() ||
            bytes[5] != 't'.code.toByte() ||
            bytes[6] != 'y'.code.toByte() ||
            bytes[7] != 'p'.code.toByte()
        ) {
            return false
        }
        val rawSize = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        val brandOffset: Int
        val boxEnd: Int
        when {
            rawSize == 1 -> {
                if (bytes.size < 24) return false
                var ext = 0L
                for (i in 8..15) ext = (ext shl 8) or (bytes[i].toLong() and 0xFFL)
                brandOffset = 16
                val maxEnd = minOf(bytes.size, 256)
                boxEnd = if (ext < 0L || ext > maxEnd.toLong()) maxEnd else ext.toInt()
            }
            rawSize == 0 -> {
                brandOffset = 8
                boxEnd = minOf(bytes.size, 256)
            }
            rawSize < 12 -> return false
            else -> {
                brandOffset = 8
                boxEnd = minOf(rawSize, bytes.size, 256)
            }
        }
        if (brandOffset + 4 > boxEnd) return false
        if (isAvifBrand(bytes, brandOffset)) return true
        var pos = brandOffset + 8
        while (pos + 4 <= boxEnd) {
            if (isAvifBrand(bytes, pos)) return true
            pos += 4
        }
        return false
    }

    private fun sanitizeNativeError(raw: String?): String =
        raw?.replace(Regex("[\\r\\n\\t\\p{Cntrl}]+"), " ")?.trim()?.take(256)?.ifEmpty { "unknown" } ?: "unknown"

    private fun isAvifBrand(bytes: ByteArray, offset: Int): Boolean =
        bytes[offset] == 'a'.code.toByte() &&
            bytes[offset + 1] == 'v'.code.toByte() &&
            bytes[offset + 2] == 'i'.code.toByte() &&
            (bytes[offset + 3] == 'f'.code.toByte() || bytes[offset + 3] == 's'.code.toByte())

    /** 检测字节流是否需要交由原生 Rust 引擎解码（JPEG XL / AVIF）。 */
    internal fun isNativeDecodedImageBytes(bytes: ByteArray): Boolean =
        isJxlBytes(bytes) || isAvifBytes(bytes)

    /** 使用原生纯 Rust 引擎解码 JPEG XL / AVIF 字节流为紧致 RGBA8888 像素。 */
    fun decodeNativeImageRgba(bytes: ByteArray): NativeImageDecodeResult? {
        if (bytes.isEmpty()) return null
        val state = ensureLoaded() ?: return null
        if (!state.packAndImageReady) return null
        val lib = state.lib
        return Arena.ofConfined().use { arena ->
            val inSeg = Win32FfmInterop.allocBytes(arena, bytes)
            withTrackedOutBuf(
                arena = arena,
                lib = lib,
                invoke = { outPtrCell, outLenCell, outCapCell ->
                    try {
                        lib.imageDecodeRgba(inSeg, bytes.size.toLong(), outPtrCell, outLenCell, outCapCell)
                    } catch (t: Throwable) {
                        AppLog.w("ArchiveCore", "原生图片解码调用异常：${t.message}")
                        MemorySegment.NULL
                    }
                },
                onResult = { respPtr, outPtr, outLen, outCap ->
                    try {
                        if (respPtr == MemorySegment.NULL) return@withTrackedOutBuf null
                        val rawJson = Win32FfmInterop.readCStringUtf8(respPtr)
                        // CONSTRAINT: Validate JSON status, dimensions, and outLen <= outCap <= budget
                        // BEFORE copying native pixels into JVM heap.
                        val root = json.parseToJsonElement(rawJson).jsonObject
                        if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                            AppLog.w("ArchiveCore", "原生图片解码失败：${sanitizeNativeError(root["error"]?.jsonPrimitive?.contentOrNull)}")
                            return@withTrackedOutBuf null
                        }
                        val width = root["width"]?.jsonPrimitive?.intOrNull ?: 0
                        val height = root["height"]?.jsonPrimitive?.intOrNull ?: 0
                        val elapsedMs = root["elapsed_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
                        if (width !in 1..MAX_RENDER_DIM || height !in 1..MAX_RENDER_DIM) return@withTrackedOutBuf null
                        val expectedBytes = Math.multiplyExact(Math.multiplyExact(width.toLong(), height.toLong()), 4L)
                        if (outPtr == MemorySegment.NULL ||
                            outLen != expectedBytes ||
                            outLen > outCap ||
                            outLen > MAX_NATIVE_RGBA_BYTES ||
                            outLen > Int.MAX_VALUE.toLong()
                        ) {
                            return@withTrackedOutBuf null
                        }
                        NativeImageDecodeResult(
                            rgbaBytes = Win32FfmInterop.readNativeBytes(outPtr, outLen),
                            width = width,
                            height = height,
                            elapsedMs = elapsedMs,
                        )
                    } catch (t: Throwable) {
                        AppLog.w("ArchiveCore", "原生图片解码失败：${t.message}")
                        null
                    }
                },
            )
        }
    }

    /** 兼容入口：使用原生纯 Rust 引擎解码 JPEG XL 字节流为紧致 RGBA8888 像素。 */
    fun decodeJxlRgba(bytes: ByteArray): NativeImageDecodeResult? = decodeNativeImageRgba(bytes)

    internal fun liveBufAllocsForTest(): Long = ensureLoaded()?.lib?.debugLiveBufAllocs() ?: 0L
    internal val imageTilesCallCountForTest = java.util.concurrent.atomic.AtomicLong(0L)

    /** O(1) 零像素解码探测图片头（支持 GRGB/JPEG/PNG/WebP/JXL/AVIF 与 EXIF 方向）。 */
    fun probeImage(bytes: ByteArray): NativeImageProbeResult? {
        if (bytes.isEmpty() || bytes.size.toLong() > MAX_NATIVE_ENTRY_BYTES) return null
        val state = ensureLoaded() ?: return null
        if (!state.imagePipelineReady) return null
        val lib = state.lib
        return Arena.ofConfined().use { arena ->
            val inSeg = Win32FfmInterop.allocBytes(arena, bytes)
            val respPtr = try {
                lib.imageProbe(inSeg, bytes.size.toLong())
            } catch (t: Throwable) {
                AppLog.w("ArchiveCore", "原生图片探测调用异常：${sanitizeNativeError(t.message)}")
                MemorySegment.NULL
            }
            if (respPtr == MemorySegment.NULL) return@use null
            try {
                val rawJson = Win32FfmInterop.readCStringUtf8(respPtr)
                val root = json.parseToJsonElement(rawJson).jsonObject
                if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) return@use null
                val w = root["width"]?.jsonPrimitive?.intOrNull ?: return@use null
                val h = root["height"]?.jsonPrimitive?.intOrNull ?: return@use null
                val fmt = root["format"]?.jsonPrimitive?.contentOrNull ?: return@use null
                val orientation = root["orientation"]?.jsonPrimitive?.intOrNull ?: 1
                if (w !in 1..MAX_RENDER_DIM || h !in 1..MAX_WEBTOON_HEIGHT) return@use null
                NativeImageProbeResult(width = w, height = h, format = fmt, orientation = orientation.coerceIn(1, 8))
            } catch (t: Throwable) {
                AppLog.w("ArchiveCore", "原生图片探测解析异常：${sanitizeNativeError(t.message)}")
                null
            } finally {
                runCatching { lib.freeStr(respPtr) }
            }
        }
    }

    /** 原生单次封面缩解与 JPEG 压缩（小图直接返回 [NativeCoverCompactResult.Passthrough]）。 */
    fun compactCoverImage(
        bytes: ByteArray,
        maxSide: Int,
        quality: Int = 85,
        passThroughMaxBytes: Int = 96 * 1024,
    ): NativeCoverCompactResult? {
        if (bytes.isEmpty() || bytes.size.toLong() > MAX_NATIVE_ENTRY_BYTES) return null
        val state = ensureLoaded() ?: return null
        if (!state.imagePipelineReady) return null
        val lib = state.lib
        return Arena.ofConfined().use { arena ->
            val inSeg = Win32FfmInterop.allocBytes(arena, bytes)
            withTrackedOutBuf(
                arena = arena,
                lib = lib,
                invoke = { outPtrCell, outLenCell, outCapCell ->
                    try {
                        lib.imageCompactCover(
                            inSeg,
                            bytes.size.toLong(),
                            maxSide.coerceIn(1, MAX_RENDER_DIM),
                            quality.coerceIn(1, 100),
                            passThroughMaxBytes.coerceAtLeast(0).toLong(),
                            outPtrCell,
                            outLenCell,
                            outCapCell,
                        )
                    } catch (t: Throwable) {
                        AppLog.w("ArchiveCore", "原生封面压缩调用异常：${sanitizeNativeError(t.message)}")
                        MemorySegment.NULL
                    }
                },
                onResult = { respPtr, outPtr, outLen, outCap ->
                    try {
                        if (respPtr == MemorySegment.NULL) return@withTrackedOutBuf null
                        val rawJson = Win32FfmInterop.readCStringUtf8(respPtr)
                        val root = json.parseToJsonElement(rawJson).jsonObject
                        if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) return@withTrackedOutBuf null
                        if (root["passthrough"]?.jsonPrimitive?.booleanOrNull == true) {
                            return@withTrackedOutBuf NativeCoverCompactResult.Passthrough
                        }
                        val w = root["width"]?.jsonPrimitive?.intOrNull ?: return@withTrackedOutBuf null
                        val h = root["height"]?.jsonPrimitive?.intOrNull ?: return@withTrackedOutBuf null
                        if (outPtr == MemorySegment.NULL || outLen <= 0L || outLen > outCap || outLen > MAX_NATIVE_ENTRY_BYTES) {
                            return@withTrackedOutBuf null
                        }
                        NativeCoverCompactResult.Encoded(
                            jpegBytes = Win32FfmInterop.readNativeBytes(outPtr, outLen),
                            width = w,
                            height = h,
                        )
                    } catch (t: Throwable) {
                        AppLog.w("ArchiveCore", "原生封面压缩解析异常：${sanitizeNativeError(t.message)}")
                        null
                    }
                },
            )
        }
    }

    /** 原生流式分片/降采样解码，返回紧致打包的连续 RGBA8888 字节与各瓦片元数据。 */
    fun decodeImageTiles(
        bytes: ByteArray,
        maxSide: Int,
        maxPixels: Long,
        allowVerticalTiling: Boolean,
        tileHeight: Int = app.gamanga.desktop.model.TILE_HEIGHT_PX,
        tileMaxWidth: Int = app.gamanga.desktop.model.READER_TILE_MAX_WIDTH,
        tileMaxTotalPixels: Long = app.gamanga.desktop.model.READER_TILE_MAX_TOTAL_PIXELS,
        decodeMaxSide: Int = app.gamanga.desktop.model.DECODE_MAX_SIDE,
    ): NativeTiledImageResult? {
        if (bytes.isEmpty() || bytes.size.toLong() > MAX_NATIVE_ENTRY_BYTES) return null
        val state = ensureLoaded() ?: return null
        if (!state.imagePipelineReady) return null
        val lib = state.lib
        imageTilesCallCountForTest.incrementAndGet()
        val specJson = buildJsonObject {
            put("max_side", maxSide.coerceAtLeast(1))
            put("max_pixels", maxPixels.coerceAtLeast(1L))
            put("allow_vertical_tiling", allowVerticalTiling)
            put("tile_height", tileHeight.coerceAtLeast(256))
            put("tile_max_width", tileMaxWidth.coerceAtLeast(1))
            put("tile_max_total_pixels", tileMaxTotalPixels.coerceAtLeast(1L))
            put("decode_max_side", decodeMaxSide.coerceAtLeast(1))
        }.toString()
        return Arena.ofConfined().use { arena ->
            val inSeg = Win32FfmInterop.allocBytes(arena, bytes)
            withTrackedOutBuf(
                arena = arena,
                lib = lib,
                invoke = { outPtrCell, outLenCell, outCapCell ->
                    try {
                        lib.imageDecodeTiles(arena, inSeg, bytes.size.toLong(), specJson, outPtrCell, outLenCell, outCapCell)
                    } catch (_: Throwable) {
                        MemorySegment.NULL
                    }
                },
                onResult = { respPtr, outPtr, outLen, outCap ->
                    try {
                        if (respPtr == MemorySegment.NULL) return@withTrackedOutBuf null
                        val rawJson = Win32FfmInterop.readCStringUtf8(respPtr)
                        val root = json.parseToJsonElement(rawJson).jsonObject
                        if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) return@withTrackedOutBuf null
                        val origW = root["orig_width"]?.jsonPrimitive?.intOrNull ?: return@withTrackedOutBuf null
                        val origH = root["orig_height"]?.jsonPrimitive?.intOrNull ?: return@withTrackedOutBuf null
                        val capped = root["capped_by_budget"]?.jsonPrimitive?.booleanOrNull ?: false
                        val needsRecheck = root["needs_vertical_tile_recheck"]?.jsonPrimitive?.booleanOrNull ?: false
                        val elapsedMs = root["elapsed_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
                        val tilesArr = root["tiles"]?.jsonArray ?: return@withTrackedOutBuf null
                        if (tilesArr.isEmpty()) return@withTrackedOutBuf null
                        if (outPtr == MemorySegment.NULL || outLen <= 0L || outLen > outCap || outLen > MAX_PIPELINE_RGBA_BYTES) {
                            return@withTrackedOutBuf null
                        }
                        val metas = ArrayList<NativeTileMeta>(tilesArr.size)
                        for (el in tilesArr) {
                            val obj = el.jsonObject
                            val tw = obj["width"]?.jsonPrimitive?.intOrNull ?: return@withTrackedOutBuf null
                            val th = obj["height"]?.jsonPrimitive?.intOrNull ?: return@withTrackedOutBuf null
                            val off = obj["byte_offset"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: return@withTrackedOutBuf null
                            val len = obj["byte_len"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: return@withTrackedOutBuf null
                            if (tw !in 1..MAX_RENDER_DIM || th !in 1..MAX_RENDER_DIM) return@withTrackedOutBuf null
                            val expected = Math.multiplyExact(Math.multiplyExact(tw.toLong(), th.toLong()), 4L)
                            if (len != expected ||
                                off < 0L ||
                                off > Int.MAX_VALUE.toLong() ||
                                len > Int.MAX_VALUE.toLong() ||
                                off > outLen - len
                            ) {
                                return@withTrackedOutBuf null
                            }
                            metas += NativeTileMeta(tw, th, off.toInt(), len.toInt())
                        }
                        NativeTiledImageResult(
                            origWidth = origW,
                            origHeight = origH,
                            cappedByBudget = capped,
                            needsVerticalTileRecheck = needsRecheck,
                            tiles = metas,
                            packedRgba = Win32FfmInterop.readNativeBytes(outPtr, outLen),
                            elapsedMs = elapsedMs,
                        )
                    } catch (t: Throwable) {
                        AppLog.w("ArchiveCore", "原生瓦片解码解析异常：${sanitizeNativeError(t.message)}")
                        null
                    }
                },
            )
        }
    }

    /** 原生单步解码 + 分片重排/旋转直出 RGBA8888 字节。 */
    fun descrambleImageToRgba(bytes: ByteArray, opsJson: String): NativeImageDecodeResult? {
        if (bytes.isEmpty() || bytes.size.toLong() > MAX_NATIVE_ENTRY_BYTES || opsJson.isBlank()) return null
        val state = ensureLoaded() ?: return null
        if (!state.imagePipelineReady) return null
        val lib = state.lib
        return Arena.ofConfined().use { arena ->
            val inSeg = Win32FfmInterop.allocBytes(arena, bytes)
            withTrackedOutBuf(
                arena = arena,
                lib = lib,
                invoke = { outPtrCell, outLenCell, outCapCell ->
                    try {
                        lib.imageDescrambleToRgba(arena, inSeg, bytes.size.toLong(), opsJson, outPtrCell, outLenCell, outCapCell)
                    } catch (_: Throwable) {
                        MemorySegment.NULL
                    }
                },
                onResult = { respPtr, outPtr, outLen, outCap ->
                    try {
                        if (respPtr == MemorySegment.NULL) return@withTrackedOutBuf null
                        val rawJson = Win32FfmInterop.readCStringUtf8(respPtr)
                        val root = json.parseToJsonElement(rawJson).jsonObject
                        if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) return@withTrackedOutBuf null
                        val w = root["width"]?.jsonPrimitive?.intOrNull ?: return@withTrackedOutBuf null
                        val h = root["height"]?.jsonPrimitive?.intOrNull ?: return@withTrackedOutBuf null
                        val elapsedMs = root["elapsed_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
                        if (w !in 1..MAX_RENDER_DIM || h !in 1..MAX_RENDER_DIM) return@withTrackedOutBuf null
                        val expected = Math.multiplyExact(Math.multiplyExact(w.toLong(), h.toLong()), 4L)
                        if (outPtr == MemorySegment.NULL || outLen != expected || outLen > outCap || outLen > MAX_PIPELINE_RGBA_BYTES) {
                            return@withTrackedOutBuf null
                        }
                        NativeImageDecodeResult(
                            rgbaBytes = Win32FfmInterop.readNativeBytes(outPtr, outLen),
                            width = w,
                            height = h,
                            elapsedMs = elapsedMs,
                        )
                    } catch (t: Throwable) {
                        AppLog.w("ArchiveCore", "原生反混淆解析异常：${sanitizeNativeError(t.message)}")
                        null
                    }
                },
            )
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

    internal fun parseGrgbHeader(header: ByteArray): Pair<Int, Int>? {
        if (header.size < 16) return null
        if (header[0] != 'G'.code.toByte() ||
            header[1] != 'R'.code.toByte() ||
            header[2] != 'G'.code.toByte() ||
            header[3] != 'B'.code.toByte()
        ) return null
        val w = (header[4].toInt() and 0xFF) or
            ((header[5].toInt() and 0xFF) shl 8) or
            ((header[6].toInt() and 0xFF) shl 16) or
            ((header[7].toInt() and 0xFF) shl 24)
        val h = (header[8].toInt() and 0xFF) or
            ((header[9].toInt() and 0xFF) shl 8) or
            ((header[10].toInt() and 0xFF) shl 16) or
            ((header[11].toInt() and 0xFF) shl 24)
        val fmt = (header[12].toInt() and 0xFF) or
            ((header[13].toInt() and 0xFF) shl 8) or
            ((header[14].toInt() and 0xFF) shl 16) or
            ((header[15].toInt() and 0xFF) shl 24)
        if (fmt != 1 || w <= 0 || h <= 0) return null
        return w to h
    }

    internal fun isCompleteGrgbFrame(bytes: ByteArray): Boolean {
        val (w, h) = parseGrgbHeader(bytes) ?: return false
        return try {
            val expected = Math.addExact(16L, Math.multiplyExact(Math.multiplyExact(w.toLong(), h.toLong()), 4L))
            bytes.size.toLong() == expected
        } catch (_: ArithmeticException) {
            false
        }
    }

    fun hasWebDavSymbols(): Boolean = ensureLoaded()?.webDavReady == true

    fun hasRemoteArchiveSymbols(): Boolean = ensureLoaded()?.remoteArchiveReady == true

    fun hasScannerSymbols(): Boolean = ensureLoaded()?.scannerReady == true

    /**
     * 使用原生 `quick-xml` 流式解析 WebDAV PROPFIND 响应。
     * 返回 [NativePropfindResult.Rejected] 时严禁调用方静默回退 DOM（防止绕过 DTD/XXE 拦截）。
     */
    fun parseWebDavPropfind(xmlBytes: ByteArray, requestUrl: String): NativePropfindResult {
        if (xmlBytes.isEmpty() || xmlBytes.size.toLong() > MAX_PROPFIND_XML_BYTES) {
            return NativePropfindResult.Unavailable
        }
        val state = ensureLoaded() ?: return NativePropfindResult.Unavailable
        if (!state.webDavReady) return NativePropfindResult.Unavailable
        val lib = state.lib
        return Arena.ofConfined().use { arena ->
            val xmlSeg = Win32FfmInterop.allocBytes(arena, xmlBytes)
            val urlSeg = if (requestUrl.isEmpty()) MemorySegment.NULL else Win32FfmInterop.allocUtf8CString(arena, requestUrl)
            val respPtr = try {
                lib.parsePropfind(xmlSeg, xmlBytes.size.toLong(), urlSeg)
            } catch (_: Throwable) {
                MemorySegment.NULL
            }
            if (respPtr == MemorySegment.NULL) return@use NativePropfindResult.Unavailable
            try {
                val raw = Win32FfmInterop.readCStringUtf8(respPtr)
                val root = json.parseToJsonElement(raw).jsonObject
                if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                    val err = root["error"]?.jsonPrimitive?.contentOrNull ?: "Invalid PROPFIND XML"
                    return@use NativePropfindResult.Rejected(err)
                }
                val arr = root["resources"]?.jsonArray ?: return@use NativePropfindResult.Ok(emptyList())
                val out = ArrayList<NativeWebDavResource>(arr.size)
                for (el in arr) {
                    val obj = el.jsonObject
                    val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: continue
                    val isDir = obj["is_directory"]?.jsonPrimitive?.booleanOrNull ?: false
                    val size = obj["size_bytes"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
                    val modified = obj["last_modified"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val etag = obj["etag"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
                    out += NativeWebDavResource(name, isDir, size, modified, etag)
                }
                NativePropfindResult.Ok(out)
            } catch (_: Throwable) {
                NativePropfindResult.Unavailable
            } finally {
                runCatching { lib.freeStr(respPtr) }
            }
        }
    }

    /** 列出远端 Range 支持的 ZIP/CBZ 归档条目（仅拉取 EOCD 与 Central Directory）。 */
    fun remoteZipList(
        sessionKey: String,
        totalLen: Long,
        rangeFetcher: NativeRangeFetcher,
    ): List<String>? {
        if (sessionKey.isBlank() || totalLen <= 0L) return null
        val state = ensureLoaded() ?: return null
        if (!state.remoteArchiveReady) return null
        val lib = state.lib
        // CONSTRAINT: Shared arena is required because native workers may invoke the callback off the calling thread.
        return Arena.ofShared().use { arena ->
            val stub = allocateRangeStub(arena, rangeFetcher)
            val respPtr = try {
                lib.remoteZipList(arena, sessionKey, totalLen, stub)
            } catch (_: Throwable) {
                MemorySegment.NULL
            }
            if (respPtr == MemorySegment.NULL) return@use null
            try {
                val raw = Win32FfmInterop.readCStringUtf8(respPtr)
                val root = json.parseToJsonElement(raw).jsonObject
                if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) return@use null
                val arr = root["entries"]?.jsonArray ?: return@use emptyList()
                arr.mapNotNull { it.jsonPrimitive.contentOrNull }
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { lib.freeStr(respPtr) }
            }
        }
    }

    /** 按需 Range 读取远端 ZIP/CBZ 的单个条目字节。 */
    fun remoteZipRead(
        sessionKey: String,
        totalLen: Long,
        entryName: String,
        rangeFetcher: NativeRangeFetcher,
    ): ByteArray? {
        if (sessionKey.isBlank() || totalLen <= 0L || entryName.isBlank()) return null
        val state = ensureLoaded() ?: return null
        if (!state.remoteArchiveReady) return null
        val lib = state.lib
        return Arena.ofShared().use { arena ->
            val stub = allocateRangeStub(arena, rangeFetcher)
            withTrackedOutBuf(
                arena = arena,
                lib = lib,
                invoke = { outPtrCell, outLenCell, outCapCell ->
                    try {
                        lib.remoteZipRead(arena, sessionKey, totalLen, entryName, stub, outPtrCell, outLenCell, outCapCell)
                    } catch (_: Throwable) {
                        MemorySegment.NULL
                    }
                },
                onResult = { respPtr, outPtr, outLen, outCap ->
                    try {
                        if (respPtr == MemorySegment.NULL) return@withTrackedOutBuf null
                        val raw = Win32FfmInterop.readCStringUtf8(respPtr)
                        val root = json.parseToJsonElement(raw).jsonObject
                        if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) return@withTrackedOutBuf null
                        if (root["found"]?.jsonPrimitive?.booleanOrNull != true) return@withTrackedOutBuf null
                        val expected = root["byte_len"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: return@withTrackedOutBuf null
                        if (expected == 0L) return@withTrackedOutBuf ByteArray(0)
                        if (expected < 0L || expected > MAX_NATIVE_ENTRY_BYTES || outPtr == MemorySegment.NULL || outLen != expected || outLen > outCap) {
                            return@withTrackedOutBuf null
                        }
                        Win32FfmInterop.readNativeBytes(outPtr, outLen)
                    } catch (_: Throwable) {
                        null
                    }
                },
            )
        }
    }

    /** 经 PDFium `FPDF_FILEACCESS` 按需 Range 探测远端 PDF 元数据。 */
    fun remotePdfInspect(
        sessionKey: String,
        totalLen: Long,
        rangeFetcher: NativeRangeFetcher,
    ): NativePdfInspectResult? {
        if (sessionKey.isBlank() || totalLen <= 0L) return null
        val state = ensureLoaded() ?: return null
        if (!state.remoteArchiveReady || !state.pdfiumReady) return null
        val lib = state.lib
        return Arena.ofShared().use { arena ->
            val stub = allocateRangeStub(arena, rangeFetcher)
            val respPtr = try {
                lib.remotePdfInspect(arena, sessionKey, totalLen, stub)
            } catch (_: Throwable) {
                MemorySegment.NULL
            }
            if (respPtr == MemorySegment.NULL) return@use null
            try {
                val raw = Win32FfmInterop.readCStringUtf8(respPtr)
                val root = json.parseToJsonElement(raw).jsonObject
                if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) return@use null
                val pageCount = root["page_count"]?.jsonPrimitive?.intOrNull ?: return@use null
                if (pageCount <= 0) return@use null
                NativePdfInspectResult(
                    pageCount = pageCount,
                    title = root["title"]?.jsonPrimitive?.contentOrNull,
                    author = root["author"]?.jsonPrimitive?.contentOrNull,
                    subject = root["subject"]?.jsonPrimitive?.contentOrNull,
                )
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { lib.freeStr(respPtr) }
            }
        }
    }

    /** 经 PDFium `FPDF_FILEACCESS` 按需 Range 渲染远端 PDF 单页为 RGBA8888 像素。 */
    fun remotePdfRenderRgba(
        sessionKey: String,
        totalLen: Long,
        pageIndex: Int,
        maxSidePx: Int,
        rangeFetcher: NativeRangeFetcher,
    ): NativePdfRenderResult? {
        if (sessionKey.isBlank() || totalLen <= 0L || pageIndex < 0) return null
        val state = ensureLoaded() ?: return null
        if (!state.remoteArchiveReady || !state.pdfiumReady) return null
        val lib = state.lib
        return Arena.ofShared().use { arena ->
            val stub = allocateRangeStub(arena, rangeFetcher)
            withTrackedOutBuf(
                arena = arena,
                lib = lib,
                invoke = { outPtrCell, outLenCell, outCapCell ->
                    try {
                        lib.remotePdfRenderRgba(
                            arena,
                            sessionKey,
                            totalLen,
                            pageIndex,
                            maxSidePx.coerceIn(64, MAX_RENDER_DIM),
                            stub,
                            outPtrCell,
                            outLenCell,
                            outCapCell,
                        )
                    } catch (_: Throwable) {
                        MemorySegment.NULL
                    }
                },
                onResult = { respPtr, outPtr, outLen, outCap ->
                    try {
                        if (respPtr == MemorySegment.NULL) return@withTrackedOutBuf null
                        val raw = Win32FfmInterop.readCStringUtf8(respPtr)
                        val root = json.parseToJsonElement(raw).jsonObject
                        if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) return@withTrackedOutBuf null
                        val w = root["width"]?.jsonPrimitive?.intOrNull ?: return@withTrackedOutBuf null
                        val h = root["height"]?.jsonPrimitive?.intOrNull ?: return@withTrackedOutBuf null
                        val elapsedMs = root["elapsed_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
                        if (!validateRgbaDimensionsAndBounds(w, h, outPtr, outLen, outCap)) {
                            return@withTrackedOutBuf null
                        }
                        NativePdfRenderResult(
                            rgbaBytes = Win32FfmInterop.readNativeBytes(outPtr, outLen),
                            width = w,
                            height = h,
                            elapsedMs = elapsedMs,
                        )
                    } catch (_: Throwable) {
                        null
                    }
                },
            )
        }
    }

    /** 驱逐指定远端归档会话的原生 Range 块缓存。 */
    fun remoteArchiveEvict(sessionKey: String) {
        if (sessionKey.isBlank()) return
        val state = loadedState ?: return
        if (!state.remoteArchiveReady) return
        runCatching { state.lib.remoteEvict(sessionKey) }
    }

    /** 使用 Win32 `FindFirstFileExW` 批量元数据并行枚举 + `blake3` 增量指纹扫描目录树。 */
    fun scanDirectoryTree(
        rootPath: Path,
        mode: String = "root",
        ignoreNames: Collection<String> = emptyList(),
        ignoreGlobs: Collection<String> = emptyList(),
        maxThreads: Int = 0,
    ): NativeScanTreeResult? {
        val state = ensureLoaded() ?: return null
        if (!state.scannerReady) return null
        val lib = state.lib
        val reqJson = buildJsonObject {
            put("root_path", rootPath.toAbsolutePath().normalize().toString())
            put("mode", mode)
            putJsonArray("ignore_names") {
                ignoreNames.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
            }
            putJsonArray("ignore_globs") {
                ignoreGlobs.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
            }
            if (maxThreads > 0) put("max_threads", maxThreads)
        }.toString()
        val respPtr = try {
            lib.scanTree(reqJson)
        } catch (_: Throwable) {
            MemorySegment.NULL
        }
        if (respPtr == MemorySegment.NULL) return null
        return try {
            val raw = Win32FfmInterop.readCStringUtf8(respPtr)
            val root = json.parseToJsonElement(raw).jsonObject
            if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) return null
            val fp = root["fingerprint"]?.jsonPrimitive?.contentOrNull
            val threadsUsed = root["threads_used"]?.jsonPrimitive?.intOrNull ?: 0
            val entriesArr = root["entries"]?.jsonArray
            val entries = entriesArr?.mapNotNull { el ->
                val obj = el.jsonObject
                val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val p = obj["path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                NativeScannedEntry(
                    name = name,
                    path = p,
                    isDir = obj["is_dir"]?.jsonPrimitive?.booleanOrNull ?: false,
                    isArchive = obj["is_archive"]?.jsonPrimitive?.booleanOrNull ?: false,
                    sizeBytes = obj["size_bytes"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
                    mtimeMs = obj["mtime_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
                    fingerprint = obj["fingerprint"]?.jsonPrimitive?.contentOrNull,
                )
            }
            NativeScanTreeResult(fingerprint = fp, entries = entries, threadsUsed = threadsUsed)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { lib.freeStr(respPtr) }
        }
    }

    internal fun ensureLoadedForTest(): GamangaArchiveCoreFfm? = ensureLoaded()?.lib

    private fun writeLe32(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
