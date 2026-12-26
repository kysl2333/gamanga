package app.gamanga.desktop.plugin

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.Win32FfmInterop
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock

/**
 * `gamanga_plugin_core.dll` 的 JDK 25 Panama FFM 原生方法句柄集合（ABI v1）。
 *
 * CONSTRAINT: 所有实例通过原生注册表内的不透明 `u64 instance_id` 寻址，杜绝跨 FFI 裸指针 UAF；
 * 所有返回堆字符串或堆缓冲区的原生调用必须成对调用 `gamanga_plugin_free_str` / `gamanga_plugin_free_buf`。
 */
internal class GamangaPluginCoreFfm(
    private val lookup: SymbolLookup,
) {
    private fun required(name: String, desc: FunctionDescriptor): MethodHandle =
        Win32FfmInterop.bindRequired(lookup, name, desc)

    private fun optional(name: String, desc: FunctionDescriptor): MethodHandle? =
        Win32FfmInterop.bindOptional(lookup, name, desc)

    private val abiVersionH = required(
        "gamanga_plugin_abi_version",
        FunctionDescriptor.of(ValueLayout.JAVA_INT),
    )
    private val liveBufAllocsH = required(
        "gamanga_plugin_debug_live_buf_allocs",
        FunctionDescriptor.of(ValueLayout.JAVA_LONG),
    )
    private val liveStrAllocsH = required(
        "gamanga_plugin_debug_live_str_allocs",
        FunctionDescriptor.of(ValueLayout.JAVA_LONG),
    )
    private val createH = required(
        "gamanga_plugin_create",
        FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS),
    )
    private val loadScriptH = required(
        "gamanga_plugin_load_script",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
        ),
    )
    private val callStartH = required(
        "gamanga_plugin_call_start",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
        ),
    )
    private val callResumeH = required(
        "gamanga_plugin_call_resume",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
        ),
    )
    private val cancelH = required(
        "gamanga_plugin_cancel",
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG),
    )
    private val destroyH = required(
        "gamanga_plugin_destroy",
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG),
    )
    private val rearrangeRgbaH = required(
        "gamanga_plugin_rearrange_rgba",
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
        ),
    )
    private val invokeImageOnResponseH = required(
        "gamanga_plugin_invoke_image_on_response",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
        ),
    )
    private val freeStrH = required(
        "gamanga_plugin_free_str",
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS),
    )
    private val freeBufH = required(
        "gamanga_plugin_free_buf",
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG),
    )

    // ABI v2 (optional)
    private val httpRequestH = optional(
        "gamanga_plugin_http_request",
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
    private val httpDownloadToFileH = optional(
        "gamanga_plugin_http_download_to_file",
        FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS),
    )
    private val httpCancelH = optional(
        "gamanga_plugin_http_cancel",
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG),
    )

    val hasHttpSymbols: Boolean
        get() = httpRequestH != null && httpDownloadToFileH != null && httpCancelH != null

    fun abiVersion(): Int = abiVersionH.invokeExact() as Int

    fun liveBufAllocs(): Long = liveBufAllocsH.invokeExact() as Long

    fun liveStrAllocs(): Long = liveStrAllocsH.invokeExact() as Long

    fun create(configJson: String?): String = Arena.ofConfined().use { arena ->
        val cfgSeg = if (configJson.isNullOrBlank()) {
            MemorySegment.NULL
        } else {
            arena.allocateFrom(configJson, StandardCharsets.UTF_8)
        }
        val ptr = createH.invokeExact(cfgSeg) as MemorySegment
        consumeOwnedString(ptr)
    }

    fun loadScript(instanceId: Long, source: String, filename: String): String = Arena.ofConfined().use { arena ->
        val srcSeg = arena.allocateFrom(source, StandardCharsets.UTF_8)
        val fileSeg = arena.allocateFrom(filename, StandardCharsets.UTF_8)
        val ptr = loadScriptH.invokeExact(instanceId, srcSeg, fileSeg) as MemorySegment
        consumeOwnedString(ptr)
    }

    fun callStart(
        instanceId: Long,
        method: String,
        argsJson: String,
        timeoutMs: Long,
    ): String = Arena.ofConfined().use { arena ->
        val methodSeg = arena.allocateFrom(method, StandardCharsets.UTF_8)
        val argsSeg = arena.allocateFrom(argsJson, StandardCharsets.UTF_8)
        val ptr = callStartH.invokeExact(instanceId, methodSeg, argsSeg, timeoutMs) as MemorySegment
        consumeOwnedString(ptr)
    }

    fun callResume(
        instanceId: Long,
        callId: Long,
        effectId: Long,
        ok: Boolean,
        payloadJson: String,
        timeoutMs: Long,
    ): String = Arena.ofConfined().use { arena ->
        val payloadSeg = arena.allocateFrom(payloadJson, StandardCharsets.UTF_8)
        val ptr = callResumeH.invokeExact(
            instanceId,
            callId,
            effectId,
            if (ok) 1 else 0,
            payloadSeg,
            timeoutMs,
        ) as MemorySegment
        consumeOwnedString(ptr)
    }

    fun cancel(instanceId: Long): Int = cancelH.invokeExact(instanceId) as Int

    fun destroy(instanceId: Long): Int = destroyH.invokeExact(instanceId) as Int

    fun rearrangeRgba(
        rgba: ByteArray,
        width: Int,
        height: Int,
        opsJson: String,
    ): Pair<String, ByteArray?> = Arena.ofConfined().use { arena ->
        val inSeg = if (rgba.isEmpty()) {
            MemorySegment.NULL
        } else {
            val seg = arena.allocate(rgba.size.toLong())
            MemorySegment.copy(rgba, 0, seg, ValueLayout.JAVA_BYTE, 0, rgba.size)
            seg
        }
        val opsSeg = arena.allocateFrom(opsJson, StandardCharsets.UTF_8)
        val outPtrSeg = arena.allocate(ValueLayout.ADDRESS)
        val outLenSeg = arena.allocate(ValueLayout.JAVA_LONG)
        val outCapSeg = arena.allocate(ValueLayout.JAVA_LONG)

        val statusPtr = rearrangeRgbaH.invokeExact(
            inSeg,
            rgba.size.toLong(),
            width,
            height,
            opsSeg,
            outPtrSeg,
            outLenSeg,
            outCapSeg,
        ) as MemorySegment
        consumeStatusAndBuf(statusPtr, outPtrSeg, outLenSeg, outCapSeg)
    }

    fun invokeImageOnResponse(
        instanceId: Long,
        callbackId: String,
        input: ByteArray,
        timeoutMs: Long,
    ): Pair<String, ByteArray?> = Arena.ofConfined().use { arena ->
        val cbSeg = arena.allocateFrom(callbackId, StandardCharsets.UTF_8)
        val inSeg = if (input.isEmpty()) {
            MemorySegment.NULL
        } else {
            val seg = arena.allocate(input.size.toLong())
            MemorySegment.copy(input, 0, seg, ValueLayout.JAVA_BYTE, 0, input.size)
            seg
        }
        val outPtrSeg = arena.allocate(ValueLayout.ADDRESS)
        val outLenSeg = arena.allocate(ValueLayout.JAVA_LONG)
        val outCapSeg = arena.allocate(ValueLayout.JAVA_LONG)

        val statusPtr = invokeImageOnResponseH.invokeExact(
            instanceId,
            cbSeg,
            inSeg,
            input.size.toLong(),
            timeoutMs,
            outPtrSeg,
            outLenSeg,
            outCapSeg,
        ) as MemorySegment
        consumeStatusAndBuf(statusPtr, outPtrSeg, outLenSeg, outCapSeg)
    }

    fun httpRequest(
        reqJson: String,
        body: ByteArray?,
    ): Pair<String, ByteArray?> = Arena.ofConfined().use { arena ->
        val h = httpRequestH ?: return """{"ok":false,"error_kind":"io","error":"http ABI unavailable"}""" to null
        val reqSeg = arena.allocateFrom(reqJson, StandardCharsets.UTF_8)
        val bodyLen = body?.size?.toLong() ?: 0L
        val bodySeg = if (body == null || body.isEmpty()) {
            MemorySegment.NULL
        } else {
            val seg = arena.allocate(bodyLen)
            MemorySegment.copy(body, 0, seg, ValueLayout.JAVA_BYTE, 0, body.size)
            seg
        }
        val outPtrSeg = arena.allocate(ValueLayout.ADDRESS)
        val outLenSeg = arena.allocate(ValueLayout.JAVA_LONG)
        val outCapSeg = arena.allocate(ValueLayout.JAVA_LONG)
        val statusPtr = h.invokeExact(
            reqSeg,
            bodySeg,
            bodyLen,
            outPtrSeg,
            outLenSeg,
            outCapSeg,
        ) as MemorySegment
        consumeStatusAndBuf(statusPtr, outPtrSeg, outLenSeg, outCapSeg)
    }

    fun httpDownloadToFile(reqJson: String): String = Arena.ofConfined().use { arena ->
        val h = httpDownloadToFileH ?: return """{"ok":false,"error_kind":"io","error":"download ABI unavailable"}"""
        val reqSeg = arena.allocateFrom(reqJson, StandardCharsets.UTF_8)
        val ptr = h.invokeExact(reqSeg) as MemorySegment
        consumeOwnedString(ptr)
    }

    fun httpCancel(requestId: Long): Int {
        val h = httpCancelH ?: return 0
        return h.invokeExact(requestId) as Int
    }

    private fun consumeStatusAndBuf(
        statusPtr: MemorySegment,
        outPtrSeg: MemorySegment,
        outLenSeg: MemorySegment,
        outCapSeg: MemorySegment,
    ): Pair<String, ByteArray?> {
        val bufPtr = outPtrSeg.get(ValueLayout.ADDRESS, 0)
        val bufLen = outLenSeg.get(ValueLayout.JAVA_LONG, 0)
        val bufCap = outCapSeg.get(ValueLayout.JAVA_LONG, 0)
        var statusJson = ""
        var outBytes: ByteArray? = null
        try {
            statusJson = consumeOwnedString(statusPtr)
            if (bufPtr != MemorySegment.NULL && bufPtr.address() != 0L && bufLen > 0L) {
                outBytes = bufPtr.reinterpret(bufLen).toArray(ValueLayout.JAVA_BYTE)
            }
        } finally {
            if (bufPtr != MemorySegment.NULL && bufPtr.address() != 0L && bufCap > 0L) {
                freeBufH.invokeExact(bufPtr, bufLen, bufCap)
            }
        }
        return statusJson to outBytes
    }

    private fun consumeOwnedString(ptr: MemorySegment): String {
        if (ptr == MemorySegment.NULL || ptr.address() == 0L) {
            return """{"ok":false,"error":"native returned null pointer"}"""
        }
        return try {
            ptr.reinterpret(Long.MAX_VALUE).getString(0, StandardCharsets.UTF_8)
        } finally {
            freeStrH.invokeExact(ptr)
        }
    }
}

/**
 * 单个隔离 JS 插件实例的原生句柄包装。
 *
 * CONSTRAINT: 使用 `lifecycleLock` 读写锁保护实例销毁与并发 `cancel()`，
 * 同时用独立 `execLock` 串行化 JS 调用，确保 `cancel()` 绝不被长耗时 JS 执行阻塞。
 */
class NativePluginHandle internal constructor(
    private val lib: GamangaPluginCoreFfm,
    private val instanceId: Long,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val lifecycleLock = ReentrantReadWriteLock()
    private val execLock = ReentrantLock()

    val isClosed: Boolean get() = closed.get()

    fun loadScript(source: String, filename: String = "plugin.js"): String {
        val readLock = lifecycleLock.readLock()
        readLock.lock()
        try {
            check(!closed.get()) { "NativePluginHandle is closed" }
            return execLock.withLock {
                check(!closed.get()) { "NativePluginHandle is closed" }
                lib.loadScript(instanceId, source, filename)
            }
        } finally {
            readLock.unlock()
        }
    }

    fun callStart(method: String, argsJson: String, timeoutMs: Long): String {
        val readLock = lifecycleLock.readLock()
        readLock.lock()
        try {
            check(!closed.get()) { "NativePluginHandle is closed" }
            return execLock.withLock {
                check(!closed.get()) { "NativePluginHandle is closed" }
                lib.callStart(instanceId, method, argsJson, timeoutMs)
            }
        } finally {
            readLock.unlock()
        }
    }

    fun callResume(
        callId: Long,
        effectId: Long,
        ok: Boolean,
        payloadJson: String,
        timeoutMs: Long,
    ): String {
        val readLock = lifecycleLock.readLock()
        readLock.lock()
        try {
            check(!closed.get()) { "NativePluginHandle is closed" }
            return execLock.withLock {
                check(!closed.get()) { "NativePluginHandle is closed" }
                lib.callResume(instanceId, callId, effectId, ok, payloadJson, timeoutMs)
            }
        } finally {
            readLock.unlock()
        }
    }

    fun invokeImageOnResponse(
        callbackId: String,
        input: ByteArray,
        timeoutMs: Long,
    ): Pair<String, ByteArray?> {
        val readLock = lifecycleLock.readLock()
        readLock.lock()
        try {
            check(!closed.get()) { "NativePluginHandle is closed" }
            return execLock.withLock {
                check(!closed.get()) { "NativePluginHandle is closed" }
                lib.invokeImageOnResponse(instanceId, callbackId, input, timeoutMs)
            }
        } finally {
            readLock.unlock()
        }
    }

    /** 立即向 QuickJS 中断标志写入取消信号（可从任意协程或取消钩子并发调用）。 */
    fun cancel() {
        val readLock = lifecycleLock.readLock()
        readLock.lock()
        try {
            if (!closed.get()) {
                lib.cancel(instanceId)
            }
        } finally {
            readLock.unlock()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // 先触发原生中断，避免持有 execLock 的在途脚本阻塞关闭。
        runCatching { lib.cancel(instanceId) }
        val writeLock = lifecycleLock.writeLock()
        writeLock.lock()
        try {
            lib.destroy(instanceId)
        } finally {
            writeLock.unlock()
        }
    }
}

/**
 * `gamanga_plugin_core.dll` 原生加载器与 FFM 门面。
 */
object NativePluginBridge {
    const val DLL_NAME = "gamanga_plugin_core.dll"
    const val MIN_SUPPORTED_ABI_VERSION = 1
    const val MAX_SUPPORTED_ABI_VERSION = 2

    const val DEFAULT_MEMORY_LIMIT_BYTES = 64L * 1024L * 1024L
    const val DEFAULT_MAX_STACK_BYTES = 2L * 1024L * 1024L
    const val MIN_MAX_STACK_BYTES = 256L * 1024L
    const val MAX_STACK_BYTES_CAP = 4L * 1024L * 1024L
    const val DEFAULT_MAX_PENDING_EFFECTS = 64
    internal const val MAX_DOWNLOAD_FILE_BYTES = 4L * 1024L * 1024L * 1024L

    private val json = Json { ignoreUnknownKeys = true }
    private val loadLock = Any()

    private data class LoadedPluginState(
        val lib: GamangaPluginCoreFfm,
        val abiVersion: Int,
        val dllFile: File,
    )

    @Volatile
    private var loadedState: LoadedPluginState? = null

    @Volatile
    private var lastError: String? = null

    internal fun lastLoadError(): String? = lastError

    fun candidateBinDirs(): List<File> = buildList {
        System.getProperty("gamanga.pluginCoreDir")
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !it.startsWith("\\\\") && !it.startsWith("//") }
            ?.let { raw ->
                val f = File(raw)
                if (f.isAbsolute && f.isDirectory) add(f)
            }
        add(File(PluginPaths.rootDir(), "plugin/bin"))
        add(File(PluginPaths.rootDir(), "archive/bin"))
        add(File(PluginPaths.rootDir(), "translate/bin"))
        // CONSTRAINT: 仅在仓库检出内探测本地 sidecar 构建产物，避免发行版从不可信目录启动时发生 DLL 侧载。
        val userDir = File(System.getProperty("user.dir") ?: ".")
        if (listOf("gradlew.bat", "gradlew", "../gradlew.bat", "../gradlew").any { File(userDir, it).isFile }) {
            add(File(userDir, "sidecar/target/release"))
            add(File(userDir, "../sidecar/target/release"))
        }
    }.map { runCatching { it.canonicalFile }.getOrDefault(it.absoluteFile) }
        .distinctBy { it.absolutePath }

    data class DiagnosticSnapshot(
        val loaded: Boolean,
        val abiVersion: Int?,
        val dllPath: String?,
        val lastError: String?,
        val liveAllocs: Long,
    )

    /** 零副作用只读状态快照（不触发 native DLL 加载）。 */
    fun diagnosticStatus(): DiagnosticSnapshot {
        val state = loadedState
        return DiagnosticSnapshot(
            loaded = state != null,
            abiVersion = state?.abiVersion,
            dllPath = state?.dllFile?.absolutePath,
            lastError = lastError,
            liveAllocs = if (state != null) {
                runCatching { state.lib.liveStrAllocs() + state.lib.liveBufAllocs() }.getOrDefault(-1L)
            } else {
                0L
            },
        )
    }

    private fun ensureLoaded(
        binDirs: List<File>? = null,
    ): LoadedPluginState? {
        loadedState?.let { return it }
        if (binDirs == null) {
            PluginPaths.awaitBundledSeedReady(timeoutMs = 2000L)
        }
        val effectiveDirs = binDirs ?: candidateBinDirs()
        synchronized(loadLock) {
            loadedState?.let { return it }

            val resolvedDir = effectiveDirs.firstOrNull { dir -> File(dir, DLL_NAME).isFile }
            if (resolvedDir == null) {
                lastError = "未在候选目录找到 $DLL_NAME：${effectiveDirs.joinToString()}"
                return null
            }

            val coreDll = File(resolvedDir, DLL_NAME)
            return try {
                Win32FfmInterop.withDllDirectory(resolvedDir) {
                    val lookup = SymbolLookup.libraryLookup(coreDll.toPath(), Arena.global())
                    val lib = GamangaPluginCoreFfm(lookup)
                    val abi = lib.abiVersion()
                    if (abi !in MIN_SUPPORTED_ABI_VERSION..MAX_SUPPORTED_ABI_VERSION) {
                        throw IllegalStateException(
                            "$DLL_NAME ABI 不兼容（支持 $MIN_SUPPORTED_ABI_VERSION..$MAX_SUPPORTED_ABI_VERSION，实际 $abi）",
                        )
                    }
                    LoadedPluginState(lib = lib, abiVersion = abi, dllFile = coreDll).also {
                        loadedState = it
                        lastError = null
                    }
                }
            } catch (t: Throwable) {
                lastError = "${t::class.simpleName}: ${t.message}"
                AppLog.w("PluginCore", "加载 $DLL_NAME 失败：$lastError")
                null
            }
        }
    }

    fun isAvailable(binDirs: List<File>? = null): Boolean = ensureLoaded(binDirs) != null

    fun abiVersion(binDirs: List<File>? = null): Int? = ensureLoaded(binDirs)?.abiVersion

    fun liveAllocs(): Long {
        val lib = ensureLoaded()?.lib ?: return 0L
        return lib.liveStrAllocs() + lib.liveBufAllocs()
    }

    fun createHandle(
        memoryLimitBytes: Long = DEFAULT_MEMORY_LIMIT_BYTES,
        maxStackBytes: Long = DEFAULT_MAX_STACK_BYTES,
        maxPendingEffects: Int = DEFAULT_MAX_PENDING_EFFECTS,
        loadTimeoutMs: Long = 15_000L,
        binDirs: List<File> = candidateBinDirs(),
    ): NativePluginHandle {
        val state = ensureLoaded(binDirs)
            ?: throw IllegalStateException("$DLL_NAME 不可用，无法创建插件运行时实例（${lastError ?: "unknown"}）")
        val cfg = buildJsonObject {
            put("memory_limit_bytes", memoryLimitBytes.coerceIn(4L * 1024 * 1024, 256L * 1024 * 1024))
            put("max_stack_bytes", maxStackBytes.coerceIn(MIN_MAX_STACK_BYTES, MAX_STACK_BYTES_CAP))
            put("max_pending_effects", maxPendingEffects.coerceIn(1, 256))
            put("load_timeout_ms", loadTimeoutMs.coerceIn(50L, 120_000L))
        }.toString()
        val raw = state.lib.create(cfg)
        val obj = json.parseToJsonElement(raw).jsonObject
        val ok = obj["ok"]?.jsonPrimitive?.booleanOrNull == true
        val id = obj["instance_id"]?.jsonPrimitive?.longOrNull
        if (!ok || id == null) {
            val err = obj["error"]?.jsonPrimitive?.contentOrNull ?: "gamanga_plugin_create failed"
            throw IllegalStateException(err)
        }
        return NativePluginHandle(state.lib, id)
    }

    internal data class RearrangedRgba(
        val rgba: ByteArray,
        val width: Int,
        val height: Int,
    )

    /** 原生 RGBA 像素块重排（返回重排后像素与输出尺寸，单次 FFM 往返）。 */
    internal fun rearrangeRgbaWithSize(
        rgba: ByteArray,
        width: Int,
        height: Int,
        opsJson: String,
        binDirs: List<File> = candidateBinDirs(),
    ): RearrangedRgba {
        val state = ensureLoaded(binDirs)
            ?: throw IllegalStateException("$DLL_NAME 不可用，无法执行原生像素重排")
        val (statusRaw, bytes) = state.lib.rearrangeRgba(rgba, width, height, opsJson)
        val obj: JsonObject = json.parseToJsonElement(statusRaw).jsonObject
        val ok = obj["ok"]?.jsonPrimitive?.booleanOrNull == true
        if (!ok || bytes == null) {
            val err = obj["error"]?.jsonPrimitive?.contentOrNull ?: "native rearrange_rgba failed"
            throw IllegalArgumentException(err)
        }
        val outW = obj["width"]?.jsonPrimitive?.longOrNull?.toInt()
            ?: throw IllegalStateException("native rearrange_rgba missing output width")
        val outH = obj["height"]?.jsonPrimitive?.longOrNull?.toInt()
            ?: throw IllegalStateException("native rearrange_rgba missing output height")
        return RearrangedRgba(rgba = bytes, width = outW, height = outH)
    }

    /** 原生 RGBA 像素块重排（用于插件图片解扰，单次 FFM 往返）。 */
    internal fun rearrangeRgba(
        rgba: ByteArray,
        width: Int,
        height: Int,
        opsJson: String,
        binDirs: List<File> = candidateBinDirs(),
    ): ByteArray = rearrangeRgbaWithSize(rgba, width, height, opsJson, binDirs).rgba

    private val nextHttpRequestId = java.util.concurrent.atomic.AtomicLong(1L)

    internal enum class SsrfMode(val wireName: String) {
        NONE("none"),
        STRICT("strict"),
        ALLOW_LOOPBACK("allow_loopback"),
    }

    internal data class NativeHttpResult(
        val ok: Boolean,
        val status: Int,
        val headers: Map<String, List<String>>,
        val finalUrl: String?,
        val body: ByteArray,
        val errorKind: String?,
        val error: String?,
        val protocol: String,
    )

    internal data class NativeDownloadResult(
        val ok: Boolean,
        val status: Int?,
        val headers: Map<String, List<String>>,
        val bytesWritten: Long,
        val resumedFrom: Long,
        val errorKind: String?,
        val error: String?,
    )

    internal fun allocateHttpRequestId(): Long = nextHttpRequestId.getAndIncrement()

    internal fun isNativeHttpAvailable(binDirs: List<File>? = null): Boolean {
        val state = ensureLoaded(binDirs) ?: return false
        return state.abiVersion >= 2 && state.lib.hasHttpSymbols
    }

    internal fun cancelHttpRequest(requestId: Long) {
        if (requestId <= 0L) return
        val state = loadedState ?: return
        if (state.lib.hasHttpSymbols) {
            runCatching { state.lib.httpCancel(requestId) }
        }
    }

    internal fun executeHttpRequest(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
        proxyUrl: String? = null,
        ssrfMode: SsrfMode = SsrfMode.NONE,
        chromeEmulation: Boolean = true,
        autoDecompress: Boolean = true,
        discardBody: Boolean = false,
        timeoutMs: Long = 30_000L,
        maxBodyBytes: Long = 64L * 1024L * 1024L,
        requestId: Long = allocateHttpRequestId(),
        binDirs: List<File>? = null,
    ): NativeHttpResult {
        val state = ensureLoaded(binDirs)
            ?: return NativeHttpResult(false, 0, emptyMap(), null, ByteArray(0), "io", "$DLL_NAME unavailable", "")
        if (!state.lib.hasHttpSymbols) {
            return NativeHttpResult(false, 0, emptyMap(), null, ByteArray(0), "io", "HTTP ABI unavailable", "")
        }
        val reqJson = buildJsonObject {
            put("method", method)
            put("url", url)
            putJsonObject("headers") {
                headers.forEach { (k, v) -> put(k, v) }
            }
            if (!proxyUrl.isNullOrBlank()) put("proxy_url", proxyUrl)
            put("ssrf_mode", ssrfMode.wireName)
            put("chrome_emulation", chromeEmulation)
            put("auto_decompress", autoDecompress)
            put("discard_body", discardBody)
            put("timeout_ms", timeoutMs.coerceIn(100L, 300_000L))
            put("max_body_bytes", maxBodyBytes.coerceIn(1L, 256L * 1024L * 1024L))
            put("request_id", requestId)
        }.toString()
        val (statusRaw, bodyBytes) = state.lib.httpRequest(reqJson, body)
        val obj = runCatching { json.parseToJsonElement(statusRaw).jsonObject }.getOrNull()
            ?: return NativeHttpResult(false, 0, emptyMap(), null, ByteArray(0), "io", "Invalid native HTTP JSON", "")
        val ok = obj["ok"]?.jsonPrimitive?.booleanOrNull == true
        val status = obj["status"]?.jsonPrimitive?.intOrNull ?: 0
        val headersMap = parseHeaderListMap(obj["headers"] as? JsonObject)
        return NativeHttpResult(
            ok = ok,
            status = status,
            headers = headersMap,
            finalUrl = obj["final_url"]?.jsonPrimitive?.contentOrNull,
            body = bodyBytes ?: ByteArray(0),
            errorKind = obj["error_kind"]?.jsonPrimitive?.contentOrNull,
            error = obj["error"]?.jsonPrimitive?.contentOrNull,
            protocol = obj["protocol"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }

    internal fun downloadToFile(
        url: String,
        headers: Map<String, String>,
        targetPath: String,
        partPath: String? = null,
        proxyUrl: String? = null,
        ssrfMode: SsrfMode = SsrfMode.NONE,
        chromeEmulation: Boolean = true,
        resume: Boolean = true,
        maxBytes: Long = 64L * 1024L * 1024L,
        timeoutMs: Long = 60_000L,
        idleTimeoutMs: Long = 30_000L,
        verifyImageMagic: Boolean = true,
        keepPartOnError: Boolean = true,
        requestId: Long = allocateHttpRequestId(),
        binDirs: List<File>? = null,
    ): NativeDownloadResult {
        val state = ensureLoaded(binDirs)
            ?: return NativeDownloadResult(false, null, emptyMap(), 0L, 0L, "io", "$DLL_NAME unavailable")
        if (!state.lib.hasHttpSymbols) {
            return NativeDownloadResult(false, null, emptyMap(), 0L, 0L, "io", "Download ABI unavailable")
        }
        val reqJson = buildJsonObject {
            put("url", url)
            putJsonObject("headers") {
                headers.forEach { (k, v) -> put(k, v) }
            }
            if (!proxyUrl.isNullOrBlank()) put("proxy_url", proxyUrl)
            put("ssrf_mode", ssrfMode.wireName)
            put("chrome_emulation", chromeEmulation)
            put("target_path", targetPath)
            if (!partPath.isNullOrBlank()) put("part_path", partPath)
            put("resume", resume)
            put("max_bytes", maxBytes.coerceIn(1L, MAX_DOWNLOAD_FILE_BYTES))
            put("timeout_ms", timeoutMs.coerceIn(500L, 600_000L))
            put("idle_timeout_ms", idleTimeoutMs.coerceIn(500L, 180_000L))
            put("verify_image_magic", verifyImageMagic)
            put("keep_part_on_error", keepPartOnError)
            put("request_id", requestId)
        }.toString()
        val raw = state.lib.httpDownloadToFile(reqJson)
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: return NativeDownloadResult(false, null, emptyMap(), 0L, 0L, "io", "Invalid native download JSON")
        return NativeDownloadResult(
            ok = obj["ok"]?.jsonPrimitive?.booleanOrNull == true,
            status = obj["status"]?.jsonPrimitive?.intOrNull,
            headers = parseHeaderListMap(obj["headers"] as? JsonObject),
            bytesWritten = obj["bytes_written"]?.jsonPrimitive?.longOrNull ?: 0L,
            resumedFrom = obj["resumed_from"]?.jsonPrimitive?.longOrNull ?: 0L,
            errorKind = obj["error_kind"]?.jsonPrimitive?.contentOrNull,
            error = obj["error"]?.jsonPrimitive?.contentOrNull,
        )
    }

    private fun parseHeaderListMap(obj: JsonObject?): Map<String, List<String>> {
        if (obj == null || obj.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, List<String>>(obj.size)
        for ((k, v) in obj.entries) {
            val arr = v as? kotlinx.serialization.json.JsonArray ?: continue
            out[k] = arr.mapNotNull { it.jsonPrimitive.contentOrNull }
        }
        return out
    }
}
