package app.gamanga.desktop.plugin

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.SafeFileOps
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceGuardRegistry
import app.gamanga.desktop.source.SourceRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** 持久化在 `registry.json` 中的单个插件元数据。 */
internal data class PersistedPluginEntry(
    val key: String,
    val name: String,
    val version: String,
    val minAppVersion: String = "1.0.0",
    val url: String = "",
    val scriptFileName: String,
    val sha256: String,
    val enabled: Boolean = true,
    val requiresBrowser: Boolean = false,
    val installedAtMs: Long,
    val sourceUrl: String? = null,
)

/** 面向 UI 与业务层的已安装插件状态快照。 */
data class InstalledPluginRecord(
    val key: String,
    val name: String,
    val version: String,
    val minAppVersion: String = "1.0.0",
    val url: String = "",
    val sha256: String,
    val enabled: Boolean,
    val loaded: Boolean,
    val requiresBrowser: Boolean,
    val installedAtMs: Long,
    val sourceUrl: String? = null,
    val loadError: String? = null,
    val hasAccount: Boolean = false,
    val isLogged: Boolean = false,
    val accountLabel: String? = null,
) {
    val sourceId: SourceId get() = SourceId.plugin(key)
}

/** 单个已加载插件的账号能力与当前登录状态快照。 */
data class PluginAccountSnapshot(
    val key: String,
    val name: String,
    val isLogged: Boolean,
    val accountLabel: String? = null,
    val schema: PluginAccountSchema,
    val effectiveWebviewUrl: String? = null,
    val allowedCookieHosts: Set<String> = emptySet(),
)

/** 单个已加载插件的可编辑配置快照（主站地址覆写 + 插件声明的通用 settings）。 */
data class PluginSettingsSnapshot(
    val key: String,
    val name: String,
    val defaultUrl: String,
    val customBaseUrl: String,
    val schema: List<PluginSettingField>,
    val values: Map<String, String>,
)

/** 兼容 Venera 生态 `index.json` 的远程仓库插件条目（支持扩展形态、语言、浏览器/登录与专用标识）。 */
data class PluginRepositoryEntry(
    val key: String,
    val name: String,
    val version: String,
    val fileName: String,
    val description: String = "",
    val resolvedScriptUrl: String,
    val sha256: String? = null,
    val updatedAt: String? = null,
    val category: String = "",
    val languages: List<String> = emptyList(),
    val nsfw: Boolean = false,
    val requiresBrowser: Boolean = false,
    val requiresLogin: Boolean = false,
    val isDedicated: Boolean = false,
    val tags: List<String> = emptyList(),
)

/** 远端文本下载响应（含最终落地 URL，用于解析相对脚本路径）。 */
data class RemoteTextFetchResult(
    val finalUrl: String,
    val body: String,
)

/**
 * 可独立实例化的 JS 源插件生命周期管理器（供生产单例 [PluginManager] 与隔离单测复用）。
 *
 * 目录布局（位于 `<pluginsRoot>/sources/`）：
 * - `registry.json`：已安装插件元数据与启用开关；
 * - `scripts/<key>.js`：经沙箱校验后受控落盘的插件脚本；
 * - `kv/<key>.json`：每插件隔离的持久化键值存储。
 */
/** 插件装配生命周期，供发现页与浏览页区分启动加载、就绪与退出关停，避免闪烁虚假空态。 */
enum class PluginLifecycleState {
    IDLE,
    LOADING,
    READY,
    SHUTTING_DOWN,
}

class PluginManagerEngine(
    private val rootDirProvider: () -> Path,
    private val limits: PluginSandboxLimits = PluginSandboxLimits(),
    private val httpFetcher: suspend (url: String, maxBytes: Long) -> RemoteTextFetchResult = { url, maxBytes ->
        fetchRemoteTextSafely(url, maxBytes, limits)
    },
    private val pluginHttpExecutor: (suspend (PluginHttpRequest) -> PluginHttpResponse)? = null,
    private val browserBackend: PluginBrowserBackend = JcefPluginBrowserBackend,
    private val handleFactory: () -> NativePluginHandle = { NativePluginBridge.createHandle() },
    private val registerAdapter: (SourceAdapter) -> Unit = { adapter -> SourceRegistry.registerDynamic(adapter) },
    private val unregisterAdapter: (SourceId) -> Boolean = { id -> SourceRegistry.unregisterDynamic(id) },
    private val clearGuard: (SourceId) -> Unit = { id -> SourceGuardRegistry.clear(id) },
    private val onFlushAdapters: () -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val mutex = Mutex()
    private val activeLock = Any()
    private val shuttingDown = AtomicBoolean(false)
    @Volatile
    private var startupBatchActive = false
    // CONSTRAINT: startupFirstPublished and startupLastPublishMs are mutated/read only while holding `mutex`.
    private var startupFirstPublished = false
    private var startupLastPublishMs = 0L
    private val activeAdapters = ConcurrentHashMap<String, JsPluginSourceAdapter>()
    private val kvStores = ConcurrentHashMap<String, FilePluginKvStore>()
    // Fixed striped mutex array so uninstall/reinstall never orphans or duplicates a lock slot for the same plugin key.
    private val accountMutexStripes = Array(ACCOUNT_MUTEX_STRIPES) { Mutex() }
    private val loadErrors = ConcurrentHashMap<String, String>()
    private val _plugins = MutableStateFlow<List<InstalledPluginRecord>>(emptyList())
    private val _savedRepositories = MutableStateFlow<List<String>>(emptyList())
    private val _availableUpdates = MutableStateFlow<Map<String, PluginRepositoryEntry>>(emptyMap())
    private val _lifecycleState = MutableStateFlow(PluginLifecycleState.IDLE)
    private var activeLoadCount = 0

    val plugins: StateFlow<List<InstalledPluginRecord>> = _plugins.asStateFlow()
    val savedRepositories: StateFlow<List<String>> = _savedRepositories.asStateFlow()
    val availableUpdates: StateFlow<Map<String, PluginRepositoryEntry>> = _availableUpdates.asStateFlow()
    val lifecycleState: StateFlow<PluginLifecycleState> = _lifecycleState.asStateFlow()

    /**
     * 在应用首帧前标记即将进入启动插件装配，避免用户立即切入发现/浏览页时闪现空态提示。
     * `PluginManager` 单例为进程级不可重启实例；单测如需独立生命周期请直接实例化 `PluginManagerEngine`。
     */
    fun beginStartupLoad() {
        synchronized(activeLock) {
            if (!shuttingDown.get() && _lifecycleState.value == PluginLifecycleState.IDLE) {
                _lifecycleState.value = PluginLifecycleState.LOADING
            }
        }
    }

    private fun accountMutexFor(normalizedKey: String): Mutex =
        accountMutexStripes[(normalizedKey.hashCode() and 0x7FFF_FFFF) % ACCOUNT_MUTEX_STRIPES]

    private fun kvStoreFor(kvDir: Path, key: String): FilePluginKvStore = synchronized(activeLock) {
        if (shuttingDown.get()) throw IllegalStateException("应用正在退出")
        kvStores.computeIfAbsent(key) {
            FilePluginKvStore(
                storeFile = kvDir.resolve("$key.json").toAbsolutePath().normalize(),
                boundaryRoot = kvDir,
            )
        }
    }

    /**
     * 启动时读取 `registry.json` 并按插件隔离并发装配所有 `enabled = true` 的脚本。
     * 单个插件损坏或初始化异常仅记录其 [InstalledPluginRecord.loadError]，不影响其他插件。
     */
    suspend fun loadAllEnabled(): List<InstalledPluginRecord> = withContext(Dispatchers.IO) {
        synchronized(activeLock) {
            if (shuttingDown.get()) return@withContext _plugins.value
            activeLoadCount++
            _lifecycleState.value = PluginLifecycleState.LOADING
        }
        try {
        val (root, toLoad) = mutex.withLock {
            if (shuttingDown.get()) return@withContext _plugins.value
            val r = ensureRootDir()
            _savedRepositories.value = readSavedRepositoriesLocked(r)
            val entries = readRegistryLocked(r)
            val pending = mutableListOf<PersistedPluginEntry>()
            for (entry in entries) {
                if (!entry.enabled) {
                    loadErrors.remove(entry.key)
                } else if (!activeAdapters.containsKey(entry.key)) {
                    pending.add(entry)
                }
            }
            if (pending.isEmpty()) {
                return@withContext publishSnapshotLocked(entries)
            }
            r to pending
        }

        val concurrency = Semaphore(LOAD_CONCURRENCY_LIMIT)
        val batchEnabled = toLoad.size > 1
        if (batchEnabled) {
            startupBatchActive = true
            startupFirstPublished = false
            startupLastPublishMs = 0L
        }
        // CONSTRAINT: 启动装配逐个增量注册并按 pluginOpMutex 隔离，避免单个慢插件阻塞其余快插件挂载；
        // 多插件并发加载期间首插件立即发布，后续按 180ms 合批刷新，避免冷启动瞬间触发十余次全局重组。
        try {
            coroutineScope {
                toLoad.map { entry ->
                    async(Dispatchers.IO) {
                        concurrency.withPermit {
                            if (shuttingDown.get()) return@withPermit
                            pluginOpMutex(entry.key).withLock {
                                loadAndRegisterEntryLocked(root, entry, logPrefix = "加载插件")
                            }
                        }
                    }
                }.awaitAll()
            }
        } finally {
            if (batchEnabled) {
                startupBatchActive = false
            }
        }

        val finalSnapshot = mutex.withLock {
            publishSnapshotLocked(readRegistryLocked(root))
        }
        onFlushAdapters()
        finalSnapshot
        } finally {
            synchronized(activeLock) {
                activeLoadCount = (activeLoadCount - 1).coerceAtLeast(0)
                if (activeLoadCount == 0 && !shuttingDown.get()) {
                    _lifecycleState.value = PluginLifecycleState.READY
                }
            }
        }
    }

    /**
     * 按需优先装配单个已启用插件（绕过批量启动的并发信号量排队），用于冷启动立刻点击书架漫画或阅读器时秒开。
     */
    suspend fun ensurePluginLoaded(sourceId: SourceId): Boolean {
        if (sourceId.isLocal || sourceId.isSelfHosted) return false
        val normKey = sourceId.raw.trim().lowercase().removePrefix("plugin:")
        if (!SourceId.isValidPluginKey(normKey)) return false
        if (synchronized(activeLock) { activeAdapters.containsKey(normKey) }) {
            if (startupBatchActive) onFlushAdapters()
            return true
        }
        return withContext(Dispatchers.IO) {
            pluginOpMutex(normKey).withLock {
                if (shuttingDown.get()) return@withLock false
                if (synchronized(activeLock) { activeAdapters.containsKey(normKey) }) {
                    if (startupBatchActive) onFlushAdapters()
                    return@withLock true
                }
                val (root, entry) = mutex.withLock {
                    val r = ensureRootDir()
                    val found = readRegistryLocked(r).firstOrNull { it.key == normKey && it.enabled }
                    r to found
                }
                if (entry == null) return@withLock false
                loadAndRegisterEntryLocked(root, entry, logPrefix = "按需加载插件", forcePublish = true)
            }
        }
    }

    /**
     * 在已持有 [pluginOpMutex] 的前提下装配并注册单个已启用插件，确保协程取消时及时释放原生句柄不泄露。
     */
    private suspend fun loadAndRegisterEntryLocked(
        root: Path,
        entry: PersistedPluginEntry,
        logPrefix: String,
        forcePublish: Boolean = false,
    ): Boolean {
        if (shuttingDown.get()) return false
        if (synchronized(activeLock) { activeAdapters.containsKey(entry.key) }) return true
        var prepared: JsPluginSourceAdapter? = null
        var loadError: String? = null
        try {
            val adapter = prepareEntryAdapter(root, entry)
            if (shuttingDown.get()) {
                runCatching { adapter.close() }
                return false
            }
            prepared = adapter
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val msg = t.message?.takeIf { it.isNotBlank() } ?: t::class.simpleName.orEmpty()
            AppLog.w("PluginManager", "$logPrefix ${entry.key} 失败：$msg")
            loadError = msg
        }
        return try {
            var shouldFlushAfterUnlock = false
            val loaded = mutex.withLock {
                val latestEntries = readRegistryLocked(root)
                val stillEnabled = latestEntries.any { it.key == entry.key && it.enabled }
                val adapter = prepared
                prepared = null
                var ok = false
                if (adapter != null) {
                    val registered = synchronized(activeLock) {
                        if (shuttingDown.get() || !stillEnabled || activeAdapters.containsKey(entry.key)) {
                            false
                        } else {
                            activeAdapters[entry.key] = adapter
                            true
                        }
                    }
                    if (!registered) {
                        runCatching { adapter.close() }
                        ok = synchronized(activeLock) { activeAdapters.containsKey(entry.key) }
                    } else {
                        try {
                            registerAdapter(adapter)
                            loadErrors.remove(entry.key)
                            ok = true
                        } catch (t: Throwable) {
                            synchronized(activeLock) {
                                activeAdapters.remove(entry.key, adapter)
                            }
                            runCatching { adapter.close() }
                            loadErrors[entry.key] = t.message?.takeIf { it.isNotBlank() }
                                ?: t::class.simpleName.orEmpty()
                        }
                    }
                } else if (loadError != null && stillEnabled && !activeAdapters.containsKey(entry.key)) {
                    loadErrors[entry.key] = loadError
                }
                val shouldPublishNow = if (forcePublish || !startupBatchActive) {
                    true
                } else {
                    val now = clockMs()
                    if (!startupFirstPublished || now - startupLastPublishMs >= STARTUP_PUBLISH_COALESCE_MS) {
                        startupFirstPublished = true
                        startupLastPublishMs = now
                        true
                    } else {
                        false
                    }
                }
                if (shouldPublishNow) {
                    shouldFlushAfterUnlock = true
                    publishSnapshotLocked(latestEntries)
                }
                ok
            }
            if (shouldFlushAfterUnlock) {
                onFlushAdapters()
            }
            loaded
        } catch (ce: CancellationException) {
            prepared?.let { runCatching { it.close() } }
            throw ce
        }
    }

    /** 从本地 `.js` 文件导入并立即启用插件（有界流式读取，消除大小检查与读取间的 TOCTOU）。 */
    suspend fun installFromLocalFile(file: Path): InstalledPluginRecord = withContext(Dispatchers.IO) {
        val norm = file.toAbsolutePath().normalize()
        require(Files.exists(norm, LinkOption.NOFOLLOW_LINKS)) { "所选插件文件不存在" }
        require(!SafeFileOps.isLinkOrJunction(norm)) { "出于安全考虑，拒绝导入符号链接或目录联结文件" }
        require(Files.isRegularFile(norm, LinkOption.NOFOLLOW_LINKS)) { "所选路径不是常规文件" }
        val bytes = readBoundedBytes(norm, MAX_SCRIPT_BYTES)
        require(bytes.isNotEmpty()) { "插件脚本文件为空" }
        val scriptSource = bytes.toString(StandardCharsets.UTF_8)
        installFromScript(
            scriptSource = scriptSource,
            displayFileName = norm.fileName?.toString().orEmpty().ifBlank { "plugin.js" },
            sourceUrl = null,
            expectedSha256 = null,
        )
    }

    /**
     * 校验、持久化并热挂载一段 Venera 超集 JS 插件脚本。
     * 若存在同 `key` 的旧版本插件，先完成新脚本落盘与沙箱实例化，再无缝替换并关闭旧句柄；
     * 若注册表写入或动态挂载失败，自动回滚脚本文件并释放新句柄，保持磁盘与内存一致。
     */
    suspend fun installFromScript(
        scriptSource: String,
        displayFileName: String = "plugin.js",
        sourceUrl: String? = null,
        expectedSha256: String? = null,
    ): InstalledPluginRecord = withContext(Dispatchers.IO) {
        check(!shuttingDown.get()) { "应用正在退出，无法安装插件" }
        require(scriptSource.isNotBlank()) { "插件脚本内容不能为空" }
        val scriptBytes = scriptSource.toByteArray(StandardCharsets.UTF_8)
        require(scriptBytes.size.toLong() <= MAX_SCRIPT_BYTES) {
            "插件脚本超过大小上限（最大 ${MAX_SCRIPT_BYTES / (1024 * 1024)} MiB）"
        }
        val actualSha256 = sha256Hex(scriptBytes)
        val normalizedExpected = expectedSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (normalizedExpected != null && normalizedExpected != actualSha256) {
            throw SecurityException("插件脚本 SHA-256 校验失败（预期 $normalizedExpected，实际 $actualSha256）")
        }

        val (root, scriptsDir, kvDir) = mutex.withLock {
            check(!shuttingDown.get()) { "应用正在退出，无法安装插件" }
            val r = ensureRootDir()
            Triple(r, ensureSubdirLocked(r, SCRIPTS_DIR_NAME), ensureSubdirLocked(r, KV_DIR_NAME))
        }

        // CONSTRAINT: Parse and initialize the JS runtime outside the global manager mutex so
        // installing multiple distinct plugins proceeds in parallel without blocking each other.
        val liveAdapter = JsPluginSourceAdapter.load(
            scriptSource = scriptSource,
            filename = displayFileName,
            limits = limits,
            kvStoreProvider = { manifest ->
                require(SourceId.isValidPluginKey(manifest.key)) { "插件 key 非法：${manifest.key}" }
                kvStoreFor(kvDir, manifest.key)
            },
            httpExecutor = pluginHttpExecutor,
            browserBackend = browserBackend,
            handleFactory = handleFactory,
        )

        val manifest = liveAdapter.manifest
        val key = manifest.key
        val scriptFileName = "$key.js"
        val scriptPath = scriptsDir.resolve(scriptFileName).toAbsolutePath().normalize()
        if (!SafeFileOps.isStrictlyWithinBoundary(scriptPath, scriptsDir)) {
            runCatching { liveAdapter.close() }
            throw IllegalArgumentException("插件脚本落盘路径越界：$scriptPath")
        }

        try {
            pluginOpMutex(key).withLock {
                val record = mutex.withLock {
                    check(!shuttingDown.get()) { "应用正在退出，无法安装插件" }
                    val previousScriptContent: String? = if (
                    Files.exists(scriptPath, LinkOption.NOFOLLOW_LINKS) &&
                    !SafeFileOps.isLinkOrJunction(scriptPath) &&
                    Files.isRegularFile(scriptPath, LinkOption.NOFOLLOW_LINKS)
                ) {
                    runCatching { Files.readString(scriptPath, StandardCharsets.UTF_8) }.getOrNull()
                } else {
                    null
                }

                var scriptWritten = false
                var registryWritten = false
                val currentEntries = readRegistryLocked(root)
                try {
                    check(!shuttingDown.get()) { "应用正在退出，中止插件挂载" }
                    writeStringAtomically(scriptPath, scriptSource, scriptsDir)
                    scriptWritten = true

                    val sanitizedSourceUrl = sourceUrl?.trim()?.takeIf { it.isNotEmpty() }
                    val existingIndex = currentEntries.indexOfFirst { it.key == key }
                    val existingEntry = if (existingIndex >= 0) currentEntries[existingIndex] else null
                    val newEntry = PersistedPluginEntry(
                        key = key,
                        name = manifest.name,
                        version = manifest.version,
                        minAppVersion = manifest.minAppVersion,
                        url = manifest.url,
                        scriptFileName = scriptFileName,
                        sha256 = actualSha256,
                        enabled = true,
                        requiresBrowser = manifest.capabilities.browser.requiresBrowser,
                        installedAtMs = existingEntry?.installedAtMs ?: clockMs(),
                        sourceUrl = sanitizedSourceUrl ?: existingEntry?.sourceUrl,
                    )
                    // CONSTRAINT: Preserve existing plugin order when updating/reinstalling so updated rows do not jump to the bottom.
                    val nextEntries = if (existingIndex >= 0) {
                        currentEntries.toMutableList().apply { this[existingIndex] = newEntry }
                    } else {
                        currentEntries + newEntry
                    }
                    writeRegistryLocked(root, nextEntries)
                    registryWritten = true

                    // 先完成动态源注册，成功后再在 activeLock 下原子替换 activeAdapters 并关闭旧句柄，避免与 closeAll 竞态。
                    registerAdapter(liveAdapter)
                    val previous = synchronized(activeLock) {
                        if (shuttingDown.get()) {
                            runCatching { unregisterAdapter(liveAdapter.id) }
                            throw IllegalStateException("应用正在退出，中止插件挂载")
                        }
                        activeAdapters.put(key, liveAdapter)
                    }
                    loadErrors.remove(key)
                    if (previous != null && previous !== liveAdapter) {
                        runCatching { previous.close() }
                    }
                    pruneAvailableUpdateFor(key, newEntry.version)

                    publishSnapshotLocked(nextEntries).first { it.key == key }
                } catch (t: Throwable) {
                    runCatching { liveAdapter.close() }
                    if (registryWritten) {
                        runCatching { writeRegistryLocked(root, currentEntries) }
                    }
                    if (scriptWritten) {
                        if (previousScriptContent != null) {
                            runCatching { writeStringAtomically(scriptPath, previousScriptContent, scriptsDir) }
                        } else {
                            deleteSingleFileSafely(scriptPath, scriptsDir)
                        }
                    }
                    throw t
                }
                }
                // CONSTRAINT: Flush SourceRegistry rebuild outside `mutex` to avoid nested lock ordering.
                onFlushAdapters()
                record
            }
        } catch (t: Throwable) {
            runCatching { liveAdapter.close() }
            throw t
        }
    }

    private val pluginOpMutexes = ConcurrentHashMap<String, Mutex>()

    private fun pluginOpMutex(normKey: String): Mutex =
        pluginOpMutexes.computeIfAbsent(normKey) { Mutex() }

    /** 切换已安装插件的启用状态并热加载/热卸载。 */
    suspend fun setEnabled(key: String, enabled: Boolean): InstalledPluginRecord = withContext(Dispatchers.IO) {
        val normKey = key.trim().lowercase()
        require(SourceId.isValidPluginKey(normKey)) { "插件 key 非法：$key" }

        // CONSTRAINT: 按插件粒度串行化启用/停用，且将耗时的 QuickJS init/网络探测放在全局 mutex 之外，
        // 避免单个慢插件启用时阻塞其余插件开关与注册表读写。
        pluginOpMutex(normKey).withLock {
            if (!enabled) {
                return@withLock mutex.withLock {
                    check(!shuttingDown.get()) { "应用正在退出，无法切换插件状态" }
                    val root = ensureRootDir()
                    val current = readRegistryLocked(root)
                    if (current.none { it.key == normKey }) {
                        throw IllegalArgumentException("未找到已安装插件：$normKey")
                    }
                    unregisterAdapter(SourceId.plugin(normKey))
                    activeAdapters.remove(normKey)?.let { adapter ->
                        runCatching { adapter.close() }
                    }
                    kvStores[normKey]?.let { store -> runCatching { store.flush() } }
                    loadErrors.remove(normKey)
                    val updated = current.map { if (it.key == normKey) it.copy(enabled = false) else it }
                    writeRegistryLocked(root, updated)
                    publishSnapshotLocked(updated).first { it.key == normKey }
                }
            }

            val (root, targetEntry, alreadyMounted) = mutex.withLock {
                check(!shuttingDown.get()) { "应用正在退出，无法切换插件状态" }
                val r = ensureRootDir()
                val current = readRegistryLocked(r)
                val entry = current.firstOrNull { it.key == normKey }
                    ?: throw IllegalArgumentException("未找到已安装插件：$normKey")
                Triple(r, entry, activeAdapters.containsKey(normKey))
            }

            var prepared: JsPluginSourceAdapter? = null
            if (!alreadyMounted) {
                try {
                    prepared = prepareEntryAdapter(root, targetEntry)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    val msg = t.message?.takeIf { it.isNotBlank() } ?: t::class.simpleName.orEmpty()
                    mutex.withLock {
                        val current = readRegistryLocked(root)
                        if (current.any { it.key == normKey }) {
                            loadErrors[normKey] = msg
                            val disabled = current.map { if (it.key == normKey) it.copy(enabled = false) else it }
                            writeRegistryLocked(root, disabled)
                            publishSnapshotLocked(disabled)
                        }
                    }
                    throw t
                }
            }

            try {
                val record = mutex.withLock {
                    if (shuttingDown.get()) {
                        prepared?.let { runCatching { it.close() } }
                        prepared = null
                        throw IllegalStateException("应用正在退出，已取消启用插件")
                    }
                    val current = readRegistryLocked(root)
                    if (current.none { it.key == normKey }) {
                        prepared?.let { runCatching { it.close() } }
                        prepared = null
                        throw IllegalArgumentException("未找到已安装插件：$normKey")
                    }
                    val adapter = prepared
                    prepared = null
                    if (adapter != null) {
                        val accepted = synchronized(activeLock) {
                            if (shuttingDown.get() || activeAdapters.containsKey(normKey)) {
                                false
                            } else {
                                activeAdapters[normKey] = adapter
                                true
                            }
                        }
                        if (!accepted) {
                            runCatching { adapter.close() }
                            if (shuttingDown.get()) {
                                throw IllegalStateException("应用正在退出，已取消启用插件")
                            }
                            loadErrors.remove(normKey)
                        } else {
                            try {
                                registerAdapter(adapter)
                                loadErrors.remove(normKey)
                            } catch (t: Throwable) {
                                synchronized(activeLock) {
                                    activeAdapters.remove(normKey, adapter)
                                }
                                runCatching { adapter.close() }
                                val msg = t.message?.takeIf { it.isNotBlank() } ?: t::class.simpleName.orEmpty()
                                loadErrors[normKey] = msg
                                val disabled = current.map { if (it.key == normKey) it.copy(enabled = false) else it }
                                writeRegistryLocked(root, disabled)
                                publishSnapshotLocked(disabled)
                                throw t
                            }
                        }
                    } else {
                        loadErrors.remove(normKey)
                    }
                    val updated = current.map { if (it.key == normKey) it.copy(enabled = true) else it }
                    writeRegistryLocked(root, updated)
                    publishSnapshotLocked(updated).first { it.key == normKey }
                }
                onFlushAdapters()
                record
            } catch (ce: CancellationException) {
                prepared?.let { runCatching { it.close() } }
                throw ce
            }
        }
    }

    /** 卸载插件：注销动态源、释放 QuickJS 句柄、清理风控状态并安全删除脚本与可选 KV 数据。 */
    suspend fun uninstall(key: String, clearData: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        val normKey = key.trim().lowercase()
        require(SourceId.isValidPluginKey(normKey)) { "插件 key 非法：$key" }

        pluginOpMutex(normKey).withLock {
            mutex.withLock {
                val root = ensureRootDir()
                val current = readRegistryLocked(root)
                val entry = current.firstOrNull { it.key == normKey } ?: return@withLock false

                val sourceId = SourceId.plugin(normKey)
                unregisterAdapter(sourceId)
                activeAdapters.remove(normKey)?.let { adapter ->
                    runCatching { adapter.close() }
                }
                clearGuard(sourceId)
                loadErrors.remove(normKey)

                val scriptsDir = root.resolve(SCRIPTS_DIR_NAME).toAbsolutePath().normalize()
                val scriptPath = scriptsDir.resolve(entry.scriptFileName).toAbsolutePath().normalize()
                deleteSingleFileSafely(scriptPath, scriptsDir)

                if (clearData) {
                    kvStores.remove(normKey)?.let {
                        runCatching { it.clear() }
                        runCatching { it.close() }
                    }
                    val kvDir = root.resolve(KV_DIR_NAME).toAbsolutePath().normalize()
                    val kvPath = kvDir.resolve("$normKey.json").toAbsolutePath().normalize()
                    deleteSingleFileSafely(kvPath, kvDir)
                } else {
                    kvStores.remove(normKey)?.let { runCatching { it.close() } }
                }

                val updated = current.filterNot { it.key == normKey }
                writeRegistryLocked(root, updated)
                _availableUpdates.value = _availableUpdates.value - normKey
                publishSnapshotLocked(updated)
                true
            }
        }
    }

    /**
     * 拉取并解析 Venera 兼容的插件仓库 `index.json`。
     * 强制经过 SSRF 校验与 2 MiB 大小上限，仅返回合法 `key` 且脚本地址为 `http/https` 的条目；
     * 拉取成功后自动将该仓库地址持久化至 `repositories.json`（MRU 排序）。
     */
    suspend fun fetchRepositoryIndex(indexUrl: String): List<PluginRepositoryEntry> = withContext(Dispatchers.IO) {
        val safeUrl = PluginSandboxPolicy.validateOutboundHttpUrl(
            rawUrl = indexUrl,
            allowLoopbackForTest = limits.allowLoopbackForTest,
            skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, indexUrl, limits.allowLoopbackForTest),
        )
        val fetched = httpFetcher(safeUrl, MAX_INDEX_BYTES)
        val parsed = parseRepositoryIndex(fetched.body, fetched.finalUrl)
        val enriched = enrichGitHubEntryDates(parsed, fetched.finalUrl)
        runCatching { saveRepositoryUrl(safeUrl) }
        enriched
    }

    data class PluginUpdateCheckResult(
        val updates: Map<String, PluginRepositoryEntry>,
        val failedRepos: List<String>,
        val checkedRepos: Int,
    )

    /**
     * 遍历已保存的插件仓库，检测所有已安装插件是否存在更高版本并刷新 [availableUpdates]。
     * 单个仓库拉取失败不会中断其他仓库检测。
     */
    suspend fun checkForUpdates(): Map<String, PluginRepositoryEntry> =
        checkForUpdatesDetailed().updates

    suspend fun checkForUpdatesDetailed(): PluginUpdateCheckResult = withContext(Dispatchers.IO) {
        val installedByKey = _plugins.value.associateBy { it.key }
        val repos = _savedRepositories.value.ifEmpty {
            mutex.withLock {
                val root = ensureRootDir()
                readSavedRepositoriesLocked(root).also { _savedRepositories.value = it }
            }
        }
        if (installedByKey.isEmpty() || repos.isEmpty()) {
            _availableUpdates.value = emptyMap()
            return@withContext PluginUpdateCheckResult(emptyMap(), emptyList(), 0)
        }
        val sem = Semaphore(LOAD_CONCURRENCY_LIMIT)
        val repoResults: List<Pair<String, List<PluginRepositoryEntry>?>> = coroutineScope {
            repos.map { repoUrl ->
                async {
                    sem.withPermit {
                        try {
                            val safeUrl = PluginSandboxPolicy.validateOutboundHttpUrl(
                                rawUrl = repoUrl,
                                allowLoopbackForTest = limits.allowLoopbackForTest,
                                skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, repoUrl, limits.allowLoopbackForTest),
                            )
                            val fetched = httpFetcher(safeUrl, MAX_INDEX_BYTES)
                            repoUrl to parseRepositoryIndex(fetched.body, fetched.finalUrl)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            AppLog.w("PluginManager", "检测仓库更新失败（$repoUrl）：${t.message}")
                            repoUrl to null
                        }
                    }
                }
            }.awaitAll()
        }
        val failedRepos = repoResults.filter { it.second == null }.map { it.first }
        val repoEntriesList = repoResults.mapNotNull { it.second }
        val updates = mutex.withLock {
            if (shuttingDown.get()) return@withLock emptyMap()
            val latestInstalledByKey = _plugins.value.associateBy { it.key }
            val bestRemote = LinkedHashMap<String, PluginRepositoryEntry>()
            for (entries in repoEntriesList) {
                for (entry in entries) {
                    val installed = latestInstalledByKey[entry.key] ?: continue
                    if (comparePluginVersions(entry.version, installed.version) > 0) {
                        val prev = bestRemote[entry.key]
                        if (prev == null || comparePluginVersions(entry.version, prev.version) > 0) {
                            bestRemote[entry.key] = entry
                        }
                    }
                }
            }
            _availableUpdates.value = bestRemote
            bestRemote
        }
        PluginUpdateCheckResult(
            updates = updates,
            failedRepos = failedRepos,
            checkedRepos = repos.size,
        )
    }

    private fun pruneAvailableUpdateFor(key: String, installedVersion: String) {
        val current = _availableUpdates.value
        val pending = current[key] ?: return
        if (comparePluginVersions(pending.version, installedVersion) <= 0) {
            _availableUpdates.value = current - key
        }
    }

    private suspend fun enrichGitHubEntryDates(
        entries: List<PluginRepositoryEntry>,
        finalIndexUrl: String,
    ): List<PluginRepositoryEntry> {
        if (entries.isEmpty() || entries.all { !it.updatedAt.isNullOrBlank() }) return entries
        val commitInfoUrl = resolveGitHubTreeCommitInfoUrl(finalIndexUrl) ?: return entries
        val commitDates = try {
            val safeUrl = PluginSandboxPolicy.validateOutboundHttpUrl(
                rawUrl = commitInfoUrl,
                allowLoopbackForTest = limits.allowLoopbackForTest,
                skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, commitInfoUrl, limits.allowLoopbackForTest),
            )
            val fetched = httpFetcher(safeUrl, MAX_INDEX_BYTES)
            parseGitHubTreeCommitDates(fetched.body)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyMap()
        }
        if (commitDates.isEmpty()) return entries
        return entries.map { entry ->
            if (!entry.updatedAt.isNullOrBlank()) {
                entry
            } else {
                val lookupName = entry.fileName.substringAfterLast('/')
                val date = commitDates[entry.fileName] ?: commitDates[lookupName]
                if (date != null) entry.copy(updatedAt = date) else entry
            }
        }
    }

    /** 保存并置顶一个插件仓库索引地址（自动去重并限制总数）。 */
    suspend fun saveRepositoryUrl(indexUrl: String): List<String> = withContext(Dispatchers.IO) {
        val trimmed = indexUrl.trim()
        require(trimmed.isNotEmpty()) { "仓库索引地址不能为空" }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw IllegalArgumentException("仓库索引地址格式非法：$trimmed")
        val scheme = uri.scheme?.lowercase()
        require((scheme == "http" || scheme == "https") && uri.rawUserInfo.isNullOrEmpty() && !uri.host.isNullOrBlank()) {
            "仓库索引地址仅支持合法的 http/https 链接"
        }
        mutex.withLock {
            val root = ensureRootDir()
            val current = readSavedRepositoriesLocked(root)
            val updated = (listOf(trimmed) + current.filterNot { it == trimmed }).take(MAX_SAVED_REPOSITORIES)
            writeSavedRepositoriesLocked(root, updated)
            _savedRepositories.value = updated
            updated
        }
    }

    /** 移除一条已保存的插件仓库索引地址。 */
    suspend fun removeRepositoryUrl(indexUrl: String): List<String> = withContext(Dispatchers.IO) {
        val trimmed = indexUrl.trim()
        mutex.withLock {
            val root = ensureRootDir()
            val current = readSavedRepositoriesLocked(root)
            val updated = current.filterNot { it == trimmed }
            writeSavedRepositoriesLocked(root, updated)
            _savedRepositories.value = updated
            updated
        }
    }

    private val updateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _updatingPluginIds = MutableStateFlow<Set<String>>(emptySet())
    val updatingPluginIds: StateFlow<Set<String>> = _updatingPluginIds.asStateFlow()

    /** 在管理器级持久作用域内更新已安装脚本插件，避免切设置页或主导航时中断下载。 */
    fun startUpdatePlugin(
        key: String,
        action: suspend () -> InstalledPluginRecord,
        onFinished: ((Result<InstalledPluginRecord>) -> Unit)? = null,
    ): Boolean {
        var acquired = false
        _updatingPluginIds.update { cur ->
            if (key in cur) cur else {
                acquired = true
                cur + key
            }
        }
        if (!acquired) return false
        updateScope.launch {
            val res = runCatching { action() }
            _updatingPluginIds.update { it - key }
            if (onFinished != null) {
                try {
                    withContext(Dispatchers.Main) { onFinished(res) }
                } catch (_: Throwable) {
                }
            }
        }
        return true
    }

    /** 从远程仓库条目下载脚本并校验安装。 */
    suspend fun installFromRepository(entry: PluginRepositoryEntry): InstalledPluginRecord = withContext(Dispatchers.IO) {
        val safeScriptUrl = PluginSandboxPolicy.validateOutboundHttpUrl(
            rawUrl = entry.resolvedScriptUrl,
            allowLoopbackForTest = limits.allowLoopbackForTest,
            skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, entry.resolvedScriptUrl, limits.allowLoopbackForTest),
        )
        val fetched = httpFetcher(safeScriptUrl, MAX_SCRIPT_BYTES)
        installFromScript(
            scriptSource = fetched.body,
            displayFileName = entry.fileName.ifBlank { "${entry.key}.js" },
            sourceUrl = fetched.finalUrl,
            expectedSha256 = entry.sha256,
        )
    }

    /**
     * 关闭并注销全部已挂载的插件原生句柄（应用退出时调用）。
     *
     * CONSTRAINT: 先置位 [shuttingDown] 阻断并发中的启动装配/安装再清空 [activeAdapters]，
     * 且不依赖外部协程调度器，确保桌面退出回调中零死锁、零原生句柄泄漏。
     */
    fun closeAll() {
        val drainedAdapters: List<Pair<String, JsPluginSourceAdapter>>
        val drainedKvStores: List<FilePluginKvStore>
        synchronized(activeLock) {
            shuttingDown.set(true)
            _lifecycleState.value = PluginLifecycleState.SHUTTING_DOWN
            drainedAdapters = activeAdapters.entries.map { it.key to it.value }
            activeAdapters.clear()
            drainedKvStores = kvStores.values.toList()
            kvStores.clear()
        }
        for ((key, adapter) in drainedAdapters) {
            runCatching { unregisterAdapter(SourceId.plugin(key)) }
            runCatching { adapter.close() }
        }
        for (store in drainedKvStores) {
            runCatching { store.close() }
        }
        _plugins.value = _plugins.value.map { it.copy(loaded = false) }
    }

    private suspend fun prepareEntryAdapter(root: Path, entry: PersistedPluginEntry): JsPluginSourceAdapter {
        val scriptsDir = ensureSubdirLocked(root, SCRIPTS_DIR_NAME)
        val kvDir = ensureSubdirLocked(root, KV_DIR_NAME)
        val scriptPath = scriptsDir.resolve(entry.scriptFileName).toAbsolutePath().normalize()
        require(SafeFileOps.isStrictlyWithinBoundary(scriptPath, scriptsDir)) {
            "插件脚本路径越界：${entry.scriptFileName}"
        }
        require(Files.exists(scriptPath, LinkOption.NOFOLLOW_LINKS)) {
            "插件脚本文件缺失：${entry.scriptFileName}"
        }
        require(!SafeFileOps.isLinkOrJunction(scriptPath)) {
            "插件脚本禁止为符号链接或联结：${entry.scriptFileName}"
        }
        require(Files.isRegularFile(scriptPath, LinkOption.NOFOLLOW_LINKS)) {
            "插件脚本不是常规文件：${entry.scriptFileName}"
        }
        val scriptBytes = readBoundedBytes(scriptPath, MAX_SCRIPT_BYTES)
        require(scriptBytes.isNotEmpty()) { "插件脚本为空：${entry.scriptFileName}" }

        val expectedSha = entry.sha256.trim().lowercase()
        if (expectedSha.isNotEmpty()) {
            val actualSha = sha256Hex(scriptBytes)
            if (actualSha != expectedSha) {
                throw SecurityException("插件脚本完整性校验失败（磁盘文件可能已被篡改）")
            }
        }

        val scriptSource = scriptBytes.toString(StandardCharsets.UTF_8)
        val kvStore = kvStoreFor(kvDir, entry.key)
        val adapter = JsPluginSourceAdapter.load(
            scriptSource = scriptSource,
            filename = entry.scriptFileName,
            limits = limits,
            kvStore = kvStore,
            httpExecutor = pluginHttpExecutor,
            browserBackend = browserBackend,
            handleFactory = handleFactory,
        )
        if (adapter.manifest.key != entry.key) {
            runCatching { adapter.close() }
            throw SecurityException("插件脚本 key 与注册表不一致（预期 ${entry.key}，实际 ${adapter.manifest.key}）")
        }
        return adapter
    }

    private fun ensureRootDir(): Path {
        val root = rootDirProvider().toAbsolutePath().normalize()
        Files.createDirectories(root)
        require(!SafeFileOps.isLinkOrJunction(root)) {
            "插件目录禁止为符号链接或目录联结：$root"
        }
        return root
    }

    private fun ensureSubdirLocked(root: Path, name: String): Path {
        val sub = root.resolve(name).toAbsolutePath().normalize()
        require(SafeFileOps.isStrictlyWithinBoundary(sub, root)) { "插件子目录越界：$sub" }
        Files.createDirectories(sub)
        require(!SafeFileOps.isLinkOrJunction(sub)) { "插件子目录禁止为符号链接或联结：$sub" }
        return sub
    }

    private fun readRegistryLocked(root: Path): List<PersistedPluginEntry> {
        val file = root.resolve(REGISTRY_FILE_NAME).toAbsolutePath().normalize()
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        if (SafeFileOps.isLinkOrJunction(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            AppLog.w("PluginManager", "跳过非常规或链接类型的插件注册表文件")
            return emptyList()
        }
        return runCatching {
            val bytes = readBoundedBytes(file, MAX_INDEX_BYTES)
            if (bytes.isEmpty()) return@runCatching emptyList()
            val raw = bytes.toString(StandardCharsets.UTF_8)
            val rootObj = json.parseToJsonElement(raw).jsonObject
            val arr = rootObj["plugins"]?.jsonArray ?: return@runCatching emptyList()
            arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val key = obj["key"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
                if (!SourceId.isValidPluginKey(key)) return@mapNotNull null
                val scriptFileName = obj["scriptFileName"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: "$key.js"
                PersistedPluginEntry(
                    key = key,
                    name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: key,
                    version = obj["version"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: "1.0.0",
                    minAppVersion = obj["minAppVersion"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: "1.0.0",
                    url = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                    scriptFileName = scriptFileName,
                    sha256 = obj["sha256"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                    enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
                    requiresBrowser = obj["requiresBrowser"]?.jsonPrimitive?.booleanOrNull ?: false,
                    installedAtMs = obj["installedAtMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                    sourceUrl = obj["sourceUrl"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                )
            }.distinctBy { it.key }
        }.onFailure { err ->
            AppLog.w("PluginManager", "读取插件注册表失败，按空列表恢复：${err.message}")
        }.getOrDefault(emptyList())
    }

    private fun writeRegistryLocked(root: Path, entries: List<PersistedPluginEntry>) {
        val file = root.resolve(REGISTRY_FILE_NAME).toAbsolutePath().normalize()
        val rootObj = buildJsonObject {
            put("schemaVersion", 1)
            put(
                "plugins",
                buildJsonArray {
                    for (entry in entries) {
                        add(
                            buildJsonObject {
                                put("key", entry.key)
                                put("name", entry.name)
                                put("version", entry.version)
                                put("minAppVersion", entry.minAppVersion)
                                put("url", entry.url)
                                put("scriptFileName", entry.scriptFileName)
                                put("sha256", entry.sha256)
                                put("enabled", entry.enabled)
                                put("requiresBrowser", entry.requiresBrowser)
                                put("installedAtMs", entry.installedAtMs)
                                entry.sourceUrl?.let { put("sourceUrl", it) }
                            },
                        )
                    }
                },
            )
        }
        val payload = prettyJson.encodeToString(JsonObject.serializer(), rootObj)
        writeStringAtomically(file, payload, root)
    }

    private fun readSavedRepositoriesLocked(root: Path): List<String> {
        val file = root.resolve(REPOSITORIES_FILE_NAME).toAbsolutePath().normalize()
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        if (SafeFileOps.isLinkOrJunction(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return emptyList()
        }
        return runCatching {
            val bytes = readBoundedBytes(file, MAX_REPOSITORIES_BYTES)
            if (bytes.isEmpty()) return@runCatching emptyList()
            val rootObj = json.parseToJsonElement(bytes.toString(StandardCharsets.UTF_8)).jsonObject
            val arr = rootObj["repositories"]?.jsonArray ?: return@runCatching emptyList()
            arr.mapNotNull { el ->
                val raw = el.jsonPrimitive.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val uri = runCatching { URI(raw) }.getOrNull() ?: return@mapNotNull null
                val scheme = uri.scheme?.lowercase()
                if ((scheme == "http" || scheme == "https") && uri.rawUserInfo.isNullOrEmpty() && !uri.host.isNullOrBlank()) {
                    raw
                } else {
                    null
                }
            }.distinct().take(MAX_SAVED_REPOSITORIES)
        }.onFailure { err ->
            AppLog.w("PluginManager", "读取插件仓库订阅列表失败，已忽略：${err.message}")
        }.getOrDefault(emptyList())
    }

    private fun writeSavedRepositoriesLocked(root: Path, urls: List<String>) {
        val file = root.resolve(REPOSITORIES_FILE_NAME).toAbsolutePath().normalize()
        val rootObj = buildJsonObject {
            put("schemaVersion", 1)
            put(
                "repositories",
                buildJsonArray {
                    for (url in urls.take(MAX_SAVED_REPOSITORIES)) {
                        add(kotlinx.serialization.json.JsonPrimitive(url))
                    }
                },
            )
        }
        writeStringAtomically(file, prettyJson.encodeToString(JsonObject.serializer(), rootObj), root)
    }

    private fun writeStringAtomically(target: Path, content: String, boundaryRoot: Path) {
        SafeFileOps.writeStringAtomically(target, content, boundaryRoot)
    }

    private fun deleteSingleFileSafely(target: Path, boundaryRoot: Path) {
        val normTarget = target.toAbsolutePath().normalize()
        val normRoot = boundaryRoot.toAbsolutePath().normalize()
        if (!SafeFileOps.isStrictlyWithinBoundary(normTarget, normRoot)) return
        if (!Files.exists(normTarget, LinkOption.NOFOLLOW_LINKS)) return
        if (SafeFileOps.isLinkOrJunction(normTarget)) return
        if (!Files.isRegularFile(normTarget, LinkOption.NOFOLLOW_LINKS)) return
        runCatching { Files.deleteIfExists(normTarget) }
    }

    /** 读取已加载插件的当前配置快照（未加载时返回 null）。 */
    fun getPluginSettings(key: String): PluginSettingsSnapshot? {
        val normalizedKey = key.trim().lowercase()
        val adapter = activeAdapters[normalizedKey] ?: return null
        val defaultUrl = adapter.manifest.siteUrl.trim().trimEnd('/')
            .takeIf { it.isNotEmpty() && !JsPluginSourceAdapter.isPluginScriptUrl(it) }
            ?: adapter.manifest.url.trim().trimEnd('/')
                .takeIf { it.isNotEmpty() && !JsPluginSourceAdapter.isPluginScriptUrl(it) }
            ?: ""
        return PluginSettingsSnapshot(
            key = adapter.manifest.key,
            name = adapter.manifest.name,
            defaultUrl = defaultUrl,
            customBaseUrl = adapter.customBaseUrl(),
            schema = adapter.manifest.settingsSchema,
            values = adapter.readSettingsValues(),
        )
    }

    /** 保存插件主站地址与通用配置项，立即生效并刷新插件列表显示。 */
    suspend fun updatePluginSettings(
        key: String,
        customBaseUrl: String,
        values: Map<String, String>,
    ): InstalledPluginRecord = withContext(Dispatchers.IO) {
        val normalizedKey = key.trim().lowercase()
        mutex.withLock {
            val adapter = activeAdapters[normalizedKey]
                ?: throw IllegalStateException("插件「$normalizedKey」尚未启用或未加载")
            adapter.updateSettings(customBaseUrl = customBaseUrl, values = values)
            val root = ensureRootDir()
            val entries = readRegistryLocked(root)
            val snapshot = publishSnapshotLocked(entries)
            snapshot.first { it.key == normalizedKey }
        }
    }

    /** 触发插件声明的 `settings.<settingKey>.callback` 操作按钮（不持有管理器全局锁）。 */
    suspend fun invokePluginSettingCallback(
        key: String,
        settingKey: String,
    ): String? = withContext(Dispatchers.IO) {
        val normalizedKey = key.trim().lowercase()
        val adapter = activeAdapters[normalizedKey]
            ?: throw IllegalStateException("插件「$normalizedKey」尚未启用或未加载")
        adapter.invokeSettingCallback(settingKey)
    }

    /** 读取已加载插件的账号配置与当前登录态快照（无账号能力且未处于遗留已登录态时返回 null）。 */
    fun getPluginAccount(key: String): PluginAccountSnapshot? {
        val normalizedKey = key.trim().lowercase()
        val adapter = activeAdapters[normalizedKey] ?: return null
        val logged = adapter.isLogged()
        val schema = adapter.manifest.accountSchema
            ?: if (logged) PluginAccountSchema(hasLogout = false) else return null
        if (!schema.supportsAnyLogin && !logged) return null
        val webviewUrl = adapter.effectiveWebviewLoginUrl()
        val allowedHosts = buildSet {
            webviewUrl?.let { u ->
                runCatching { URI(u).host?.trim()?.lowercase()?.trimEnd('.') }.getOrNull()?.takeIf { it.isNotEmpty() }?.let(::add)
            }
            adapter.effectiveBaseUrl().takeIf { it.isNotBlank() }?.let { u ->
                runCatching { URI(u).host?.trim()?.lowercase()?.trimEnd('.') }.getOrNull()?.takeIf { it.isNotEmpty() }?.let(::add)
            }
            adapter.capabilities.browser.allowedDomains.forEach { d ->
                val norm = d.trim().lowercase().trimStart('.').trimEnd('.')
                if (norm.isNotEmpty()) add(norm)
            }
        }
        return PluginAccountSnapshot(
            key = adapter.manifest.key,
            name = adapter.manifest.name,
            isLogged = logged,
            accountLabel = adapter.accountDisplayLabel(),
            schema = schema,
            effectiveWebviewUrl = webviewUrl,
            allowedCookieHosts = allowedHosts,
        )
    }

    /** 解析并执行异步 SSRF 校验，返回插件可安全打开的网页登录 `(url, host)`。 */
    suspend fun resolveValidatedWebviewLoginTarget(key: String): Pair<String, String> = withContext(Dispatchers.IO) {
        val normalizedKey = key.trim().lowercase()
        val adapter = mutex.withLock {
            if (shuttingDown.get()) throw IllegalStateException("应用正在退出")
            activeAdapters[normalizedKey]
                ?: throw IllegalStateException("插件「$normalizedKey」尚未启用或未加载")
        }
        adapter.validateWebviewLoginTarget()
    }

    /** 校验并返回插件可安全打开的注册页面 URL。 */
    suspend fun validateRegisterWebsiteUrl(key: String): String = withContext(Dispatchers.IO) {
        val normalizedKey = key.trim().lowercase()
        val adapter = mutex.withLock {
            if (shuttingDown.get()) throw IllegalStateException("应用正在退出")
            activeAdapters[normalizedKey]
                ?: throw IllegalStateException("插件「$normalizedKey」尚未启用或未加载")
        }
        adapter.validateRegisterWebsiteUrl()
    }

    private suspend fun withAccountAdapterLocked(
        key: String,
        action: suspend (JsPluginSourceAdapter) -> Unit,
    ): InstalledPluginRecord = withContext(Dispatchers.IO) {
        val normalizedKey = key.trim().lowercase()
        accountMutexFor(normalizedKey).withLock {
            val adapter = mutex.withLock {
                if (shuttingDown.get()) throw IllegalStateException("应用正在退出")
                activeAdapters[normalizedKey]
                    ?: throw IllegalStateException("插件「$normalizedKey」尚未启用或未加载")
            }
            action(adapter)
            mutex.withLock {
                if (shuttingDown.get() || activeAdapters[normalizedKey] !== adapter) {
                    throw IllegalStateException("插件「$normalizedKey」状态已变更，请重试")
                }
                val root = ensureRootDir()
                val entries = readRegistryLocked(root)
                val snapshot = publishSnapshotLocked(entries)
                snapshot.firstOrNull { it.key == normalizedKey }
                    ?: throw IllegalStateException("插件「$normalizedKey」已卸载或不存在")
            }
        }
    }

    /** 使用账号密码登录插件，成功后刷新已安装插件状态快照。 */
    suspend fun loginWithPassword(
        key: String,
        account: String,
        password: String,
    ): InstalledPluginRecord = withAccountAdapterLocked(key) { adapter ->
        adapter.loginWithPassword(account, password)
    }

    /** 使用 Cookie 字段登录插件，校验通过后刷新状态快照。 */
    suspend fun loginWithCookies(
        key: String,
        values: List<String>,
    ): InstalledPluginRecord = withAccountAdapterLocked(key) { adapter ->
        adapter.loginWithCookies(values)
    }

    /** 校验内嵌浏览器当前页面是否已达到插件声明的登录完成态。 */
    suspend fun checkWebviewLoginStatus(
        key: String,
        url: String,
        title: String,
    ): Boolean = withContext(Dispatchers.IO) {
        if (shuttingDown.get()) return@withContext false
        val normalizedKey = key.trim().lowercase()
        val adapter = activeAdapters[normalizedKey] ?: return@withContext false
        adapter.checkWebviewLoginStatus(url, title)
    }

    /** 完成网页登录：按真实域名隔离同步导出 Cookie 至插件容器并标记宿主登录态。 */
    suspend fun completeWebviewLoginByHost(
        key: String,
        url: String,
        cookiesByHost: Map<String, Map<String, String>>,
    ): InstalledPluginRecord = withAccountAdapterLocked(key) { adapter ->
        adapter.completeWebviewLoginByHost(url, cookiesByHost)
    }

    /** 退出插件账号登录：触发插件登出、清除隔离 Cookie 并复位宿主登录态。 */
    suspend fun logout(key: String): InstalledPluginRecord = withAccountAdapterLocked(key) { adapter ->
        adapter.logout()
    }

    private fun normalizeHost(raw: String): String =
        raw.trim().lowercase().trimStart('.').trimEnd('.')

    private fun hostMatchesPluginDomain(candidateHost: String, pluginHosts: Set<String>): Boolean {
        val norm = normalizeHost(candidateHost)
        if (norm.isEmpty()) return false
        return pluginHosts.any { ph ->
            if (norm == ph) return@any true
            if (norm.endsWith(".$ph") && !PluginSandboxPolicy.isPublicOrMultiTenantSuffix(ph)) return@any true
            ph.endsWith(".$norm") && !PluginSandboxPolicy.isPublicOrMultiTenantSuffix(norm)
        }
    }

    /** 将普通内置浏览器捕获的详细 Cookie 与 UA 同步至所有域名匹配的活跃 JS 插件。 */
    suspend fun syncBrowserSessionForDomains(
        initialDomain: String,
        landedUrl: String?,
        cookiesByUrl: Map<String, List<app.gamanga.desktop.core.webview.ExportedCefCookie>>,
        userAgent: String?,
    ): Int = withContext(Dispatchers.IO) {
        val candidateHosts = linkedSetOf<String>()
        normalizeHost(initialDomain).takeIf { it.isNotEmpty() }?.let(candidateHosts::add)
        landedUrl?.let { raw ->
            runCatching { URI(raw).host }.getOrNull()?.let { normalizeHost(it) }
                ?.takeIf { it.isNotEmpty() }?.let(candidateHosts::add)
        }
        cookiesByUrl.keys.forEach { raw ->
            runCatching { URI(raw).host }.getOrNull()?.let { normalizeHost(it) }
                ?.takeIf { it.isNotEmpty() }?.let(candidateHosts::add)
        }
        if (candidateHosts.isEmpty()) return@withContext 0

        val snapshotAdapters = synchronized(activeLock) { activeAdapters.entries.map { it.key to it.value } }
        var syncedCount = 0
        for ((key, adapter) in snapshotAdapters) {
            val pluginHosts = buildSet {
                adapter.effectiveBaseUrl().takeIf { it.isNotBlank() }?.let { u ->
                    runCatching { URI(u).host }.getOrNull()?.let { normalizeHost(it) }
                        ?.takeIf { it.isNotEmpty() }?.let(::add)
                }
                adapter.effectiveWebviewLoginUrl()?.takeIf { it.isNotBlank() }?.let { u ->
                    runCatching { URI(u).host }.getOrNull()?.let { normalizeHost(it) }
                        ?.takeIf { it.isNotEmpty() }?.let(::add)
                }
                adapter.capabilities.browser.allowedDomains.forEach { d ->
                    normalizeHost(d).takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
            if (candidateHosts.none { hostMatchesPluginDomain(it, pluginHosts) }) continue

            val filteredCookies = cookiesByUrl.filterKeys { url ->
                val h = runCatching { URI(url).host }.getOrNull().orEmpty()
                hostMatchesPluginDomain(h, pluginHosts)
            }
            val visitedUrls = buildList {
                if (!landedUrl.isNullOrBlank()) {
                    val lh = runCatching { URI(landedUrl).host }.getOrNull().orEmpty()
                    if (hostMatchesPluginDomain(lh, pluginHosts)) {
                        add(landedUrl)
                    }
                }
                val initHost = normalizeHost(initialDomain)
                if (hostMatchesPluginDomain(initHost, pluginHosts)) {
                    add("https://$initHost/")
                }
            }
            val ok = runCatching {
                accountMutexFor(key).withLock {
                    val didSync = adapter.syncSessionFromBrowser(
                        visitedUrls = visitedUrls,
                        cookiesByUrl = filteredCookies,
                        userAgent = userAgent,
                        // CONSTRAINT: Closing the general browser must not force non-WAF sites onto
                        // the 6-hour browser fetch fast path; sync cookies/UA only.
                        preferBrowser = false,
                    )
                    if (didSync && filteredCookies.isNotEmpty()) {
                        adapter.tryCompleteLoginAfterBrowserSync()
                    }
                    didSync
                }
            }.getOrDefault(false)
            if (ok) syncedCount++
        }
        if (syncedCount > 0) {
            mutex.withLock {
                val root = ensureRootDir()
                val entries = readRegistryLocked(root)
                publishSnapshotLocked(entries)
            }
        }
        syncedCount
    }

    private fun publishSnapshotLocked(entries: List<PersistedPluginEntry>): List<InstalledPluginRecord> {
        val list = entries.map { e ->
            val active = activeAdapters[e.key]
            InstalledPluginRecord(
                key = e.key,
                name = e.name,
                version = e.version,
                minAppVersion = e.minAppVersion,
                url = active?.effectiveBaseUrl()?.takeIf { it.isNotBlank() } ?: e.url,
                sha256 = e.sha256,
                enabled = e.enabled,
                loaded = active != null,
                requiresBrowser = e.requiresBrowser,
                installedAtMs = e.installedAtMs,
                sourceUrl = e.sourceUrl,
                loadError = loadErrors[e.key],
                hasAccount = active?.manifest?.accountSchema?.supportsAnyLogin == true,
                isLogged = active?.isLogged() == true,
                accountLabel = active?.accountDisplayLabel(),
            )
        }
        _plugins.value = list
        return list
    }

    companion object {
        const val MAX_SCRIPT_BYTES: Long = 2L * 1024L * 1024L
        const val MAX_INDEX_BYTES: Long = 2L * 1024L * 1024L
        private const val MAX_REPOSITORIES_BYTES: Long = 64L * 1024L
        private const val MAX_SAVED_REPOSITORIES: Int = 20
        private const val LOAD_CONCURRENCY_LIMIT: Int = 12
        private const val STARTUP_PUBLISH_COALESCE_MS: Long = 180L
        private const val ACCOUNT_MUTEX_STRIPES: Int = 32
        private const val REGISTRY_FILE_NAME = "registry.json"
        private const val REPOSITORIES_FILE_NAME = "repositories.json"
        private const val SCRIPTS_DIR_NAME = "scripts"
        private const val KV_DIR_NAME = "kv"

        private val json = Json { ignoreUnknownKeys = true }
        private val prettyJson = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
        }

        private fun readBoundedBytes(path: Path, maxBytes: Long): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0L
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n.toLong()
                    if (total > maxBytes) {
                        throw IllegalArgumentException(
                            "文件超过大小上限（最大 ${maxBytes / (1024 * 1024)} MiB）",
                        )
                    }
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        }

        internal fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append(Character.forDigit(v ushr 4, 16))
                sb.append(Character.forDigit(v and 0x0F, 16))
            }
            return sb.toString()
        }

        /** 解析兼容 Venera 生态的 `index.json`（支持顶层数组或 `{ sources / plugins: [...] }`）。 */
        internal fun parseRepositoryIndex(rawJson: String, baseIndexUrl: String): List<PluginRepositoryEntry> {
            val rootEl = json.parseToJsonElement(rawJson)
            val arr: JsonArray = when (rootEl) {
                is JsonArray -> rootEl
                is JsonObject -> rootEl["sources"]?.jsonArray
                    ?: rootEl["plugins"]?.jsonArray
                    ?: throw IllegalArgumentException("仓库索引缺少插件数组（sources/plugins）")
                else -> throw IllegalArgumentException("仓库索引格式非法：需要 JSON 数组或对象")
            }
            val baseUri = URI(baseIndexUrl)
            val baseIsHttps = baseUri.scheme.equals("https", ignoreCase = true)
            val result = mutableListOf<PluginRepositoryEntry>()
            val seenKeys = mutableSetOf<String>()
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val key = obj["key"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
                if (!SourceId.isValidPluginKey(key) || !seenKeys.add(key)) continue
                val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: key
                val version = obj["version"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: "1.0.0"
                val fileName = ((obj["fileName"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                    ?: (obj["filename"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull)
                    ?.trim().orEmpty()
                val rawUrl = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val description = obj["description"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val rawSha256 = obj["sha256"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
                val sha256 = rawSha256
                    ?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
                if (!rawSha256.isNullOrEmpty() && sha256 == null) {
                    AppLog.w("PluginManager", "仓库索引条目「$key」包含非法 sha256 格式，已忽略校验字段")
                }
                val updatedAt = extractEntryUpdatedDate(obj)
                val meta = extractEntryFormMetadata(obj, key, fileName)

                val ref = rawUrl.ifEmpty { fileName }
                if (ref.isEmpty()) continue
                val resolvedUri = runCatching { baseUri.resolve(ref) }.getOrNull() ?: continue
                val scheme = resolvedUri.scheme?.lowercase()
                if ((scheme != "http" && scheme != "https") || !resolvedUri.rawUserInfo.isNullOrEmpty()) {
                    continue
                }
                // 禁止 HTTPS 仓库索引明文降级到 HTTP 脚本地址。
                if (baseIsHttps && scheme == "http") {
                    continue
                }
                result.add(
                    PluginRepositoryEntry(
                        key = key,
                        name = name,
                        version = version,
                        fileName = fileName.ifEmpty { "$key.js" },
                        description = description,
                        resolvedScriptUrl = resolvedUri.toString(),
                        sha256 = sha256,
                        updatedAt = updatedAt,
                        category = meta.category,
                        languages = meta.languages,
                        nsfw = meta.nsfw,
                        requiresBrowser = meta.requiresBrowser,
                        requiresLogin = meta.requiresLogin,
                        isDedicated = meta.isDedicated,
                        tags = meta.tags,
                    ),
                )
            }
            return result
        }

        /** 按 SemVer 2.0.0 规范比较两个插件版本号（`left > right` 返回正数，`left < right` 返回负数）。 */
        fun comparePluginVersions(left: String, right: String): Int =
            -app.gamanga.desktop.core.SemVer.compare(current = left, target = right)

        internal fun normalizeDateLabel(raw: String?): String? {
            val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val m = Regex("(\\d{4})[-/.](\\d{1,2})[-/.](\\d{1,2})").find(s) ?: return null
            val y = m.groupValues[1].toIntOrNull() ?: return null
            val mo = m.groupValues[2].toIntOrNull() ?: return null
            val d = m.groupValues[3].toIntOrNull() ?: return null
            if (y !in 1970..2100) return null
            val validated = runCatching { java.time.LocalDate.of(y, mo, d) }.getOrNull() ?: return null
            return validated.toString()
        }

        private data class EntryFormMeta(
            val category: String,
            val languages: List<String>,
            val nsfw: Boolean,
            val requiresBrowser: Boolean,
            val requiresLogin: Boolean,
            val isDedicated: Boolean,
            val tags: List<String>,
        )

        private fun readBoolField(obj: JsonObject, vararg keys: String): Boolean? {
            for (k in keys) {
                val prim = obj[k] as? kotlinx.serialization.json.JsonPrimitive ?: continue
                val raw = prim.contentOrNull?.trim()?.lowercase() ?: continue
                if (raw == "true" || raw == "1" || raw == "yes") return true
                if (raw == "false" || raw == "0" || raw == "no") return false
            }
            return null
        }

        private fun readStringListField(obj: JsonObject, vararg keys: String): List<String> {
            for (k in keys) {
                val el = obj[k] ?: continue
                when (el) {
                    is JsonArray -> {
                        val list = el.mapNotNull { item ->
                            (item as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                        }
                        if (list.isNotEmpty()) return list
                    }
                    is kotlinx.serialization.json.JsonPrimitive -> {
                        val raw = el.contentOrNull?.trim().orEmpty()
                        if (raw.isNotEmpty()) {
                            return raw.split(',', '|', ';', '、').map { it.trim() }.filter { it.isNotEmpty() }
                        }
                    }
                    else -> Unit
                }
            }
            return emptyList()
        }

        private fun normalizeLanguageBadge(raw: String): String = when (raw.trim().lowercase()) {
            "zh", "zh-cn", "zh_cn", "zh-hans", "cn", "chs", "sc", "中文", "简中", "简体中文" -> "CN"
            "zh-tw", "zh_tw", "zh-hk", "zh-hant", "tw", "hk", "cht", "tc", "繁中", "繁体中文" -> "TW"
            "ja", "jp", "ja-jp", "日文", "日语" -> "JP"
            "en", "en-us", "en-gb", "英文", "英语" -> "EN"
            "ko", "kr", "ko-kr", "韩文", "韩语" -> "KR"
            "multi", "all", "multilingual", "多语言", "多语" -> "多语言"
            else -> raw.trim().uppercase().take(8)
        }

        private fun normalizeCategoryBadge(raw: String?): String = when (raw?.trim()?.lowercase().orEmpty()) {
            "" -> ""
            "manga", "comic", "comics", "漫画", "漫站" -> "漫画"
            "gallery", "image", "images", "illust", "doujin", "图库", "画廊", "图站" -> "图库"
            else -> raw?.trim()?.take(8).orEmpty()
        }

        private fun extractEntryFormMetadata(obj: JsonObject, key: String, fileName: String): EntryFormMeta {
            val rawCategory = listOf("category", "type", "contentType", "content_type", "kind")
                .firstNotNullOfOrNull { k -> (obj[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } }
            val category = normalizeCategoryBadge(rawCategory)
            val languages = readStringListField(obj, "languages", "lang", "language", "locales")
                .map(::normalizeLanguageBadge)
                .filter { it.isNotEmpty() }
                .distinct()
                .take(4)
            val rawTags = readStringListField(obj, "tags", "badges", "labels").distinct().take(8)
            val lowerTags = rawTags.map { it.lowercase() }.toSet()
            val nsfw = readBoolField(obj, "nsfw", "isNsfw", "r18", "adult")
                ?: (lowerTags.any { it == "nsfw" || it == "r18" || it == "18+" })
            val requiresBrowser = readBoolField(obj, "requiresBrowser", "needBrowser", "browser", "webview", "requiresWebview")
                ?: (lowerTags.any { it == "browser" || it == "webview" || it == "需浏览器" })
            val requiresLogin = readBoolField(obj, "requiresLogin", "needLogin", "login", "requiresAccount", "account")
                ?: (lowerTags.any { it == "login" || it == "需登录" })
            val formatRaw = listOf("format", "spec", "edition", "tier")
                .firstNotNullOfOrNull { k -> (obj[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim()?.lowercase() }
            val isDedicated = readBoolField(obj, "dedicated", "isDedicated", "gamangaNative", "native", "official")
                ?: (formatRaw in setOf("gamanga", "dedicated", "native") ||
                    key.startsWith("g_") ||
                    key.startsWith("g-") ||
                    fileName.lowercase().startsWith("g-") ||
                    lowerTags.any { it == "dedicated" || it == "gamanga" || it == "专用" || it == "专用插件" })
            val promotedTags = setOf(
                "nsfw", "r18", "18+",
                "dedicated", "gamanga", "专用", "专用插件", "兼容", "compat", "venera",
                "browser", "webview", "需浏览器",
                "login", "需登录",
                "manga", "comic", "comics", "漫画", "漫站",
                "gallery", "image", "images", "illust", "doujin", "图库", "画廊", "图站",
            )
            return EntryFormMeta(
                category = category,
                languages = languages,
                nsfw = nsfw,
                requiresBrowser = requiresBrowser,
                requiresLogin = requiresLogin,
                isDedicated = isDedicated,
                tags = rawTags.filter { it.lowercase() !in promotedTags },
            )
        }

        private fun extractEntryUpdatedDate(obj: JsonObject): String? {
            val keys = listOf("updatedAt", "updateDate", "updated_at", "date", "lastModified", "updateTime")
            for (k in keys) {
                val raw = (obj[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                val normalized = normalizeDateLabel(raw)
                if (normalized != null) return normalized
            }
            return null
        }

        internal fun resolveGitHubTreeCommitInfoUrl(indexUrl: String): String? {
            val uri = runCatching { URI(indexUrl) }.getOrNull() ?: return null
            val host = uri.host?.lowercase() ?: return null
            val path = uri.rawPath.orEmpty().trim('/')
            val segments = path.split('/').filter { it.isNotEmpty() }
            val (owner, repo, ref, dirSegments) = when (host) {
                "cdn.jsdelivr.net" -> {
                    if (segments.size < 4 || segments[0] != "gh") return null
                    val repoAndRef = segments[2]
                    val atIdx = repoAndRef.indexOf('@')
                    if (atIdx <= 0 || atIdx >= repoAndRef.lastIndex) return null
                    val repoName = repoAndRef.substring(0, atIdx)
                    val refName = repoAndRef.substring(atIdx + 1)
                    val dir = if (segments.size > 4) segments.subList(3, segments.size - 1) else emptyList()
                    Quad(segments[1], repoName, refName, dir)
                }
                "raw.githubusercontent.com" -> {
                    if (segments.size < 4) return null
                    val dir = if (segments.size > 4) segments.subList(3, segments.size - 1) else emptyList()
                    Quad(segments[0], segments[1], segments[2], dir)
                }
                else -> return null
            }
            val safePart = Regex("^[A-Za-z0-9._-]+$")
            fun isSafeSegment(seg: String): Boolean =
                seg != "." && seg != ".." && safePart.matches(seg)
            if (!isSafeSegment(owner) || !isSafeSegment(repo) || !isSafeSegment(ref)) return null
            if (dirSegments.any { !isSafeSegment(it) }) return null
            val suffix = if (dirSegments.isEmpty()) "" else "/" + dirSegments.joinToString("/")
            return "https://github.com/$owner/$repo/tree-commit-info/$ref$suffix"
        }

        internal fun parseGitHubTreeCommitDates(rawJson: String): Map<String, String> {
            val root = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() as? JsonObject ?: return emptyMap()
            val entriesObj = root["entries"] as? JsonObject ?: root
            val out = LinkedHashMap<String, String>()
            for ((name, value) in entriesObj) {
                val itemObj = value as? JsonObject ?: continue
                val rawDate = (itemObj["date"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                val date = normalizeDateLabel(rawDate) ?: continue
                out[name] = date
            }
            return out
        }

        private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

        private suspend fun fetchRemoteTextSafely(
            initialUrl: String,
            maxBytes: Long,
            limits: PluginSandboxLimits,
        ): RemoteTextFetchResult {
            val validatedUrl = PluginSandboxPolicy.validateOutboundHttpUrl(
                rawUrl = initialUrl,
                allowLoopbackForTest = limits.allowLoopbackForTest,
                skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, initialUrl, limits.allowLoopbackForTest),
            )
            val (finalUrl, raw) = PluginHostExecutor.executeWithValidatedRedirects(
                method = "GET",
                initialUrl = validatedUrl,
                headers = buildMap {
                    put("Accept", "application/json, text/javascript, text/plain, */*")
                    val isGitHubCommitInfo = runCatching { URI(validatedUrl) }.getOrNull()?.let {
                        it.host.equals("github.com", ignoreCase = true) &&
                            it.rawPath.orEmpty().contains("/tree-commit-info/")
                    } == true
                    if (isGitHubCommitInfo) {
                        put("X-Requested-With", "XMLHttpRequest")
                    }
                },
                body = null,
                sourceId = SourceId.UNKNOWN,
                limits = limits,
                maxBodyBytes = maxBytes,
                allowExplicitOriginAuth = false,
            )
            if (raw.status !in 200..299) {
                throw IllegalStateException("远端返回 HTTP ${raw.status}")
            }
            return RemoteTextFetchResult(
                finalUrl = finalUrl,
                body = raw.body.toString(StandardCharsets.UTF_8),
            )
        }
    }
}

/** 生产环境全局源插件管理器单例。 */
object PluginManager {
    private val engine = PluginManagerEngine(
        rootDirProvider = { PluginPaths.sourcePluginsDir().toPath() },
        registerAdapter = { adapter -> SourceRegistry.registerDynamic(adapter, rebuildNow = false) },
        onFlushAdapters = { SourceRegistry.flushPendingRebuild() },
    )

    init {
        app.gamanga.desktop.source.Http.imageFetchFallback = PluginImageBrowserFallback()
    }

    const val PREF_AUTO_CHECK_UPDATES = "plugins.autoCheckUpdates"
    const val PREF_LAST_PLUGIN_UPDATE_CHECK_AT = "plugins.lastUpdateCheckAt"
    const val AUTO_CHECK_COOLDOWN_MS = 12L * 3_600_000L

    fun isAutoCheckCooldownElapsed(
        lastCheckAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (lastCheckAtMs <= 0L) return true
        return (nowMs - lastCheckAtMs) >= AUTO_CHECK_COOLDOWN_MS
    }

    fun shouldAutoCheckUpdates(
        autoEnabled: Boolean,
        pureLocalMode: Boolean,
        installedCount: Int,
        savedRepoCount: Int,
    ): Boolean = autoEnabled && !pureLocalMode && installedCount > 0 && savedRepoCount > 0

    val plugins: StateFlow<List<InstalledPluginRecord>> get() = engine.plugins

    val savedRepositories: StateFlow<List<String>> get() = engine.savedRepositories

    val availableUpdates: StateFlow<Map<String, PluginRepositoryEntry>> get() = engine.availableUpdates

    val lifecycleState: StateFlow<PluginLifecycleState> get() = engine.lifecycleState

    val updatingPluginIds: StateFlow<Set<String>> get() = engine.updatingPluginIds

    fun startUpdatePlugin(
        key: String,
        action: suspend () -> InstalledPluginRecord,
        onFinished: ((Result<InstalledPluginRecord>) -> Unit)? = null,
    ): Boolean = engine.startUpdatePlugin(key, action, onFinished)

    fun beginStartupLoad() = engine.beginStartupLoad()

    suspend fun loadAllEnabled(): List<InstalledPluginRecord> = engine.loadAllEnabled()

    suspend fun ensurePluginLoaded(sourceId: SourceId): Boolean = engine.ensurePluginLoaded(sourceId)

    suspend fun installFromLocalFile(file: Path): InstalledPluginRecord = engine.installFromLocalFile(file)

    suspend fun installFromScript(
        scriptSource: String,
        displayFileName: String = "plugin.js",
        sourceUrl: String? = null,
        expectedSha256: String? = null,
    ): InstalledPluginRecord = engine.installFromScript(scriptSource, displayFileName, sourceUrl, expectedSha256)

    suspend fun setEnabled(key: String, enabled: Boolean): InstalledPluginRecord = engine.setEnabled(key, enabled)

    suspend fun uninstall(key: String, clearData: Boolean = true): Boolean = engine.uninstall(key, clearData)

    suspend fun fetchRepositoryIndex(indexUrl: String): List<PluginRepositoryEntry> =
        engine.fetchRepositoryIndex(indexUrl)

    suspend fun checkForUpdates(): Map<String, PluginRepositoryEntry> =
        engine.checkForUpdates()

    suspend fun checkForUpdatesDetailed(): PluginManagerEngine.PluginUpdateCheckResult =
        engine.checkForUpdatesDetailed()

    suspend fun saveRepositoryUrl(indexUrl: String): List<String> =
        engine.saveRepositoryUrl(indexUrl)

    suspend fun removeRepositoryUrl(indexUrl: String): List<String> =
        engine.removeRepositoryUrl(indexUrl)

    suspend fun installFromRepository(entry: PluginRepositoryEntry): InstalledPluginRecord =
        engine.installFromRepository(entry)

    fun getPluginSettings(key: String): PluginSettingsSnapshot? = engine.getPluginSettings(key)

    suspend fun updatePluginSettings(
        key: String,
        customBaseUrl: String,
        values: Map<String, String>,
    ): InstalledPluginRecord = engine.updatePluginSettings(key, customBaseUrl, values)

    suspend fun invokePluginSettingCallback(
        key: String,
        settingKey: String,
    ): String? = engine.invokePluginSettingCallback(key, settingKey)

    fun getPluginAccount(key: String): PluginAccountSnapshot? = engine.getPluginAccount(key)

    suspend fun resolveValidatedWebviewLoginTarget(key: String): Pair<String, String> =
        engine.resolveValidatedWebviewLoginTarget(key)

    suspend fun validateRegisterWebsiteUrl(key: String): String =
        engine.validateRegisterWebsiteUrl(key)

    suspend fun loginWithPassword(key: String, account: String, password: String): InstalledPluginRecord =
        engine.loginWithPassword(key, account, password)

    suspend fun loginWithCookies(key: String, values: List<String>): InstalledPluginRecord =
        engine.loginWithCookies(key, values)

    suspend fun checkWebviewLoginStatus(key: String, url: String, title: String): Boolean =
        engine.checkWebviewLoginStatus(key, url, title)

    suspend fun completeWebviewLoginByHost(
        key: String,
        url: String,
        cookiesByHost: Map<String, Map<String, String>>,
    ): InstalledPluginRecord = engine.completeWebviewLoginByHost(key, url, cookiesByHost)

    /**
     * 将普通内置浏览器退出/导出时捕获的详细 Cookie 与 UA 同步至所有域名匹配的活跃 JS 插件，
     * 固化过盾路由并触发网页登录 token 提取（如存在）。
     */
    suspend fun syncBrowserSessionForDomains(
        initialDomain: String,
        landedUrl: String?,
        cookiesByUrl: Map<String, List<app.gamanga.desktop.core.webview.ExportedCefCookie>>,
        userAgent: String?,
    ): Int = engine.syncBrowserSessionForDomains(initialDomain, landedUrl, cookiesByUrl, userAgent)

    suspend fun logout(key: String): InstalledPluginRecord = engine.logout(key)

    fun closeAll() = engine.closeAll()
}
