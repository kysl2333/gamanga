package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.source.isSupportedArchivePath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.ClosedWatchServiceException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.coroutines.coroutineContext
import kotlin.io.path.extension
import kotlin.io.path.name

internal enum class LocalWatcherState {
    STOPPED,
    RUNNING,
    SKIPPED_NETWORK,
    ERROR,
}

internal data class LocalWatcherStatus(
    val state: LocalWatcherState = LocalWatcherState.STOPPED,
    val watchedRoot: Path? = null,
    val message: String? = null,
    val initialReconciled: Boolean = false,
)

internal data class LocalWatcherSyncEvent(
    val seq: Long,
    val addedCount: Int,
    val updatedCount: Int,
    val missingHintCount: Int,
    val timestampMs: Long,
)

/**
 * 本机托管书库目录的实时监听会话（可独立实例化用于单元测试）。
 *
 * CONSTRAINT: Windows 下必须仅对托管根目录注册 `ExtendedWatchEventModifier.FILE_TREE`，
 * 严禁递归注册子目录，否则会锁定漫画子目录句柄导致重命名与移入回收站失败。
 */
internal class LocalDirectoryWatcherSession(
    private val repository: LibraryRepository,
    private val watchedRoot: Path,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val maxWaitMs: Long = DEFAULT_MAX_WAIT_MS,
    private val retryDelaysMs: List<Long> = DEFAULT_RETRY_DELAYS_MS,
    private val onStatusChanged: (LocalWatcherStatus) -> Unit = {},
    private val onSynced: (LocalWatcherSyncEvent) -> Unit = {},
    private val generationGuard: () -> Boolean = { true },
    private val stopDrainTimeoutMs: Long = DEFAULT_STOP_DRAIN_TIMEOUT_MS,
    private val watchServiceFactory: (Path) -> WatchService = { it.fileSystem.newWatchService() },
    private val watchRegistrar: (Path, WatchService) -> Unit = { root, service ->
        val kinds = arrayOf<java.nio.file.WatchEvent.Kind<*>>(
            StandardWatchEventKinds.ENTRY_CREATE,
            StandardWatchEventKinds.ENTRY_MODIFY,
            StandardWatchEventKinds.ENTRY_DELETE,
        )
        val fileTreeModifier = resolveFileTreeWatchModifier()
        if (fileTreeModifier != null) {
            root.register(service, kinds, fileTreeModifier)
        } else {
            AppLog.w("LocalWatcher", "当前运行时缺少 FILE_TREE 修饰符，回退为单层目录监听")
            root.register(service, kinds)
        }
    },
    private val onBeforeScanTarget: ((Path) -> Unit)? = null,
    private val onBeforeReconcileRoot: ((Path) -> Unit)? = null,
) {
    private val lifecycleLock = Any()
    private val batchLock = Any()
    private val retryLock = Any()
    private val commitLock = Any()
    private val drainLock = java.util.concurrent.locks.ReentrantLock()
    private val drainCondition = drainLock.newCondition()

    @Volatile
    private var closed = false

    @Volatile
    private var initialReconciling = false

    @Volatile
    private var initialReconciled = false

    @Volatile
    private var watchService: WatchService? = null
    private var watchThread: Thread? = null
    private var scope: CoroutineScope? = null
    private var initialReconcileJob: Job? = null

    private val inFlightTasks = AtomicInteger(0)

    private val dirtyTopLevelTargets = LinkedHashSet<Path>()
    private var overflowPending = false
    private var firstDirtyAtMs = 0L
    private var debounceJob: Job? = null

    private data class RetryState(
        val attempt: Int,
        val job: Job? = null,
    )

    private val retryStates = ConcurrentHashMap<Path, RetryState>()
    private val suppressedUntilMs = ConcurrentHashMap<Path, Long>()
    private val syncSeq = AtomicLong(0L)

    @Volatile
    private var cachedRulesKey: Pair<String, Boolean>? = null

    @Volatile
    private var cachedRules: ScanIgnoreRules.CompiledRules = ScanIgnoreRules.defaultCompiled()

    internal val isInitialReconciled: Boolean
        get() = initialReconciled

    private fun isGenerationActive(): Boolean = !closed && generationGuard()

    private fun emitStatusGated(status: LocalWatcherStatus) {
        synchronized(commitLock) {
            if (!isGenerationActive()) return
            onStatusChanged(status)
        }
    }

    private fun signalDrainWaiters() {
        drainLock.lock()
        try {
            drainCondition.signalAll()
        } finally {
            drainLock.unlock()
        }
    }

    private fun launchTracked(activeScope: CoroutineScope, block: suspend () -> Unit): Job {
        inFlightTasks.incrementAndGet()
        val job = try {
            activeScope.launch {
                block()
            }
        } catch (t: Throwable) {
            if (inFlightTasks.decrementAndGet() == 0) {
                signalDrainWaiters()
            }
            throw t
        }
        job.invokeOnCompletion {
            if (inFlightTasks.decrementAndGet() == 0) {
                signalDrainWaiters()
            }
        }
        return job
    }

    fun start() {
        val normRoot = watchedRoot.toAbsolutePath().normalize()
        if (LocalLibraryTransfer.isUncPath(normRoot)) {
            emitStatusGated(
                LocalWatcherStatus(
                    state = LocalWatcherState.SKIPPED_NETWORK,
                    watchedRoot = normRoot,
                    message = "网络共享路径不启用实时监听，将使用打开时轻量扫描",
                    initialReconciled = false,
                )
            )
            return
        }

        if (!Files.isDirectory(normRoot)) {
            val isDefaultRoot = normRoot == LocalLibraryTransfer.defaultLocalLibraryDir().toAbsolutePath().normalize()
            if (isDefaultRoot) {
                runCatching { Files.createDirectories(normRoot) }
            }
        }
        if (!Files.isDirectory(normRoot)) {
            emitStatusGated(
                LocalWatcherStatus(
                    state = LocalWatcherState.STOPPED,
                    watchedRoot = normRoot,
                    message = "托管目录尚不存在",
                    initialReconciled = false,
                )
            )
            return
        }

        synchronized(lifecycleLock) {
            if (closed || watchService != null) return
            // CONSTRAINT: 先注册单根 FILE_TREE 监听再执行首次对账；若注册中途失败必须在同作用域立即关闭已创建的 WatchService，防句柄泄漏。
            var createdService: WatchService? = null
            val ws = runCatching {
                val service = watchServiceFactory(normRoot)
                createdService = service
                watchRegistrar(normRoot, service)
                service
            }.getOrElse { err ->
                runCatching { createdService?.close() }
                AppLog.w("LocalWatcher", "无法开启本机目录实时监听（$normRoot）：${err.message}")
                emitStatusGated(
                    LocalWatcherStatus(
                        state = LocalWatcherState.ERROR,
                        watchedRoot = normRoot,
                        message = err.message ?: "系统不支持子树实时监听",
                        initialReconciled = false,
                    )
                )
                return
            }

            watchService = ws
            val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = coroutineScope
            synchronized(batchLock) {
                initialReconciling = true
                initialReconciled = false
            }

            emitStatusGated(
                LocalWatcherStatus(
                    state = LocalWatcherState.RUNNING,
                    watchedRoot = normRoot,
                    message = "正在执行首次对账",
                    initialReconciled = false,
                )
            )

            watchThread = thread(
                start = true,
                isDaemon = true,
                name = "gamanga-local-watcher",
            ) {
                runWatchLoop(ws, normRoot)
            }

            initialReconcileJob = launchTracked(coroutineScope) {
                runInitialReconcile(normRoot)
            }
        }
    }

    fun stop(drainTimeoutMs: Long = stopDrainTimeoutMs) {
        val wsToClose: WatchService?
        val threadToJoin: Thread?
        val scopeToCancel: CoroutineScope?
        val reconcileToCancel: Job?
        synchronized(lifecycleLock) {
            closed = true
            wsToClose = watchService
            watchService = null
            threadToJoin = watchThread
            watchThread = null
            scopeToCancel = scope
            scope = null
            reconcileToCancel = initialReconcileJob
            initialReconcileJob = null
        }
        reconcileToCancel?.cancel()
        synchronized(retryLock) {
            retryStates.values.forEach { it.job?.cancel() }
            retryStates.clear()
        }
        synchronized(batchLock) {
            initialReconciling = false
            debounceJob?.cancel()
            debounceJob = null
            dirtyTopLevelTargets.clear()
            overflowPending = false
            firstDirtyAtMs = 0L
        }

        val drainAction = {
            val deadlineNs = System.nanoTime() + drainTimeoutMs.coerceAtLeast(100L) * 1_000_000L
            runCatching { wsToClose?.close() }
            scopeToCancel?.cancel()
            if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
                val remMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(50L)
                runCatching { threadToJoin.join(remMs) }
            }
            awaitInFlightDrain(deadlineNs)
        }

        // CONSTRAINT: 绝不在 Swing EDT 上同步等待阻塞 I/O 或线程排空，避免界面卡死。
        if (SwingUtilities.isEventDispatchThread()) {
            scopeToCancel?.cancel()
            thread(start = true, isDaemon = true, name = "gamanga-local-watcher-drain") {
                drainAction()
            }
        } else {
            drainAction()
        }

        if (generationGuard()) {
            onStatusChanged(
                LocalWatcherStatus(
                    state = LocalWatcherState.STOPPED,
                    watchedRoot = watchedRoot.toAbsolutePath().normalize(),
                    initialReconciled = false,
                )
            )
        }
    }

    private fun awaitInFlightDrain(deadlineNs: Long) {
        drainLock.lock()
        try {
            while (inFlightTasks.get() > 0) {
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) break
                runCatching { drainCondition.awaitNanos(remainingNs) }
            }
        } finally {
            drainLock.unlock()
        }
    }

    internal fun triggerOverflowForTesting() {
        enqueueChanges(emptyList(), overflow = true)
    }

    fun suppressPath(path: Path, ttlMs: Long = DEFAULT_SUPPRESS_TTL_MS) {
        val norm = path.toAbsolutePath().normalize()
        val deadline = System.currentTimeMillis() + ttlMs.coerceAtLeast(200L)
        suppressedUntilMs[norm] = deadline
    }

    fun invalidateIgnoreRulesCache() {
        cachedRulesKey = null
    }

    private fun currentIgnoreRules(): ScanIgnoreRules.CompiledRules {
        val raw = repository.getPref(ScanIgnoreRules.PREF_SCAN_IGNORE_RULES).orEmpty()
        val defaultEnabled = repository.getPref(ScanIgnoreRules.PREF_SCAN_IGNORE_DEFAULT_ENABLED) != "0"
        val key = raw to defaultEnabled
        val existingKey = cachedRulesKey
        if (existingKey == key) return cachedRules
        val compiled = ScanIgnoreRules.compile(raw, defaultEnabled)
        cachedRules = compiled
        cachedRulesKey = key
        return compiled
    }

    private fun isSuppressed(path: Path, now: Long = System.currentTimeMillis()): Boolean {
        if (suppressedUntilMs.isEmpty()) return false
        val norm = path.toAbsolutePath().normalize()
        var matched = false
        val it = suppressedUntilMs.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value < now) {
                it.remove()
            } else if (norm == entry.key || norm.startsWith(entry.key)) {
                matched = true
            }
        }
        return matched
    }

    private fun runWatchLoop(ws: WatchService, normRoot: Path) {
        try {
            while (!closed) {
                val key = try {
                    ws.take()
                } catch (_: ClosedWatchServiceException) {
                    break
                } catch (_: InterruptedException) {
                    break
                }
                if (closed) break

                val rules = currentIgnoreRules()
                val now = System.currentTimeMillis()
                var hasChange = false
                var sawOverflow = false
                val batchTargets = LinkedHashSet<Path>()

                for (event in key.pollEvents()) {
                    val kind = event.kind()
                    if (kind == StandardWatchEventKinds.OVERFLOW) {
                        sawOverflow = true
                        hasChange = true
                        continue
                    }
                    val rel = event.context() as? Path ?: continue
                    if (rel.nameCount == 0) continue

                    val topChild = normRoot.resolve(rel.getName(0)).toAbsolutePath().normalize()
                    val topName = topChild.name
                    if (topName == MARKER_NAME || topName.startsWith('.') || topName.startsWith(".gamanga-move-")) {
                        continue
                    }
                    val fullPath = normRoot.resolve(rel).toAbsolutePath().normalize()
                    if (fullPath.name.startsWith('.') || rules.isIgnored(normRoot, fullPath)) {
                        continue
                    }
                    if (isSuppressed(fullPath, now) || isSuppressed(topChild, now)) {
                        continue
                    }
                    batchTargets.add(topChild)
                    hasChange = true
                }

                if (hasChange) {
                    enqueueChanges(batchTargets, sawOverflow)
                }

                val valid = key.reset()
                if (!valid) {
                    if (isGenerationActive()) {
                        AppLog.w("LocalWatcher", "监听键已失效，停止监听：$normRoot")
                        emitStatusGated(
                            LocalWatcherStatus(
                                state = LocalWatcherState.STOPPED,
                                watchedRoot = normRoot,
                                message = "托管目录不可访问或已被移除",
                                initialReconciled = false,
                            )
                        )
                    }
                    break
                }
            }
        } catch (t: Throwable) {
            if (isGenerationActive()) {
                AppLog.w("LocalWatcher", "实时监听循环异常退出：${t.message}")
                emitStatusGated(
                    LocalWatcherStatus(
                        state = LocalWatcherState.ERROR,
                        watchedRoot = normRoot,
                        message = t.message ?: "实时监听异常",
                        initialReconciled = false,
                    )
                )
            }
        }
    }

    private fun runInitialReconcile(normRoot: Path) {
        if (!isGenerationActive()) return
        if (Files.isDirectory(normRoot)) {
            reconcileRootAndCommit(normRoot)
        }
        if (!isGenerationActive()) return

        var drainPass = 0
        while (isGenerationActive() && drainPass < 2) {
            val hasBuffered = synchronized(batchLock) {
                dirtyTopLevelTargets.isNotEmpty() || overflowPending
            }
            if (!hasBuffered) break
            flushDirtyBatch()
            drainPass++
        }

        if (!isGenerationActive()) return
        val activeScope = scope
        synchronized(batchLock) {
            initialReconciling = false
            if (!closed && (dirtyTopLevelTargets.isNotEmpty() || overflowPending) && activeScope != null) {
                debounceJob?.cancel()
                debounceJob = launchTracked(activeScope) {
                    delay(debounceMs.coerceAtLeast(40L))
                    flushDirtyBatch()
                }
            }
        }
        if (!isGenerationActive()) return
        initialReconciled = true
        emitStatusGated(
            LocalWatcherStatus(
                state = LocalWatcherState.RUNNING,
                watchedRoot = normRoot,
                initialReconciled = true,
            )
        )
    }

    private fun enqueueChanges(targets: Collection<Path>, overflow: Boolean) {
        val activeScope = scope ?: return
        synchronized(batchLock) {
            if (closed) return
            val now = System.currentTimeMillis()
            if (firstDirtyAtMs == 0L) {
                firstDirtyAtMs = now
            }
            if (overflow) {
                overflowPending = true
            }
            dirtyTopLevelTargets.addAll(targets)
            if (initialReconciling) {
                return
            }

            val elapsed = (now - firstDirtyAtMs).coerceAtLeast(0L)
            val remainingMax = (maxWaitMs - elapsed).coerceAtLeast(40L)
            val waitMs = minOf(debounceMs, remainingMax)

            debounceJob?.cancel()
            debounceJob = launchTracked(activeScope) {
                delay(waitMs)
                flushDirtyBatch()
            }
        }
    }

    private fun reconcileRootAndCommit(normRoot: Path) {
        if (!isGenerationActive()) return
        onBeforeReconcileRoot?.invoke(normRoot)
        if (!isGenerationActive()) return
        val staged = runCatching {
            LocalLibraryTransfer.prepareSingleLocalRootReconcile(
                repository = repository,
                localRoot = normRoot,
                ignoreRules = currentIgnoreRules(),
                isSuppressed = { isSuppressed(it) },
                shouldContinue = { isGenerationActive() },
            )
        }.getOrElse { err ->
            AppLog.w("LocalWatcher", "全量对账准备失败（$normRoot）：${err.message}")
            return
        } ?: return

        val outcome = commitStagedGated(staged) ?: return
        staged.retryTopTargets.forEach { retryTarget ->
            if (isGenerationActive()) {
                scheduleRetry(retryTarget)
            }
        }
        emitSyncGated(outcome.addedCount, outcome.updatedCount, outcome.missingHintCount)
    }

    private fun commitStagedGated(staged: StagedLocalRootReconcile): LocalTargetSyncOutcome? {
        synchronized(commitLock) {
            if (!isGenerationActive()) return null
            return LocalLibraryTransfer.commitStagedLocalReconcile(
                repository = repository,
                staged = staged,
                canCommit = { isGenerationActive() },
            )
        }
    }

    private fun flushDirtyBatch() {
        if (!isGenerationActive()) return
        val targets: List<Path>
        val useFullLocalScan: Boolean
        synchronized(batchLock) {
            targets = dirtyTopLevelTargets.toList()
            useFullLocalScan = overflowPending || targets.size > FULL_RESCAN_DIRTY_THRESHOLD
            dirtyTopLevelTargets.clear()
            overflowPending = false
            firstDirtyAtMs = 0L
            debounceJob = null
        }

        val normRoot = watchedRoot.toAbsolutePath().normalize()
        if (!Files.isDirectory(normRoot)) return

        if (useFullLocalScan) {
            reconcileRootAndCommit(normRoot)
            return
        }

        val ignoreRules = currentIgnoreRules()
        var totalAdded = 0
        var totalUpdated = 0
        var totalMissing = 0

        targets.forEach { target ->
            if (!isGenerationActive()) return
            val outcome = syncOneTarget(normRoot, target, ignoreRules) ?: return
            totalAdded += outcome.addedCount
            totalUpdated += outcome.updatedCount
            totalMissing += outcome.missingHintCount
            if (outcome.needsRetry) {
                scheduleRetry(target)
            } else {
                synchronized(retryLock) {
                    retryStates.remove(target)?.job?.cancel()
                }
            }
        }
        emitSyncGated(totalAdded, totalUpdated, totalMissing)
    }

    private fun syncOneTarget(
        normRoot: Path,
        target: Path,
        ignoreRules: ScanIgnoreRules.CompiledRules,
    ): LocalTargetSyncOutcome? {
        if (!isGenerationActive()) return null
        if (isSuppressed(target)) return LocalTargetSyncOutcome()
        if (Files.isRegularFile(target) && isSupportedArchivePath(target) && !isArchiveReadyForInspect(target)) {
            return LocalTargetSyncOutcome(needsRetry = true)
        }
        onBeforeScanTarget?.invoke(target)
        if (!isGenerationActive()) return null
        val staged = runCatching {
            LocalLibraryTransfer.prepareTopLevelTargetSync(
                repository = repository,
                localRoot = normRoot,
                topTarget = target,
                ignoreRules = ignoreRules,
                isSuppressed = { isSuppressed(it) },
                shouldContinue = { isGenerationActive() },
            )
        }.getOrElse { err ->
            AppLog.w("LocalWatcher", "增量同步目标失败（${target.name}）：${err.message}")
            return LocalTargetSyncOutcome()
        } ?: return null

        return commitStagedGated(staged)
    }

    private fun scheduleRetry(target: Path) {
        val activeScope = scope ?: return
        if (!isGenerationActive()) return
        synchronized(retryLock) {
            if (!isGenerationActive()) return
            val prev = retryStates[target]
            val nextAttempt = (prev?.attempt ?: 0) + 1
            if (nextAttempt > retryDelaysMs.size) {
                prev?.job?.cancel()
                retryStates.remove(target)
                return
            }
            prev?.job?.cancel()
            val delayMs = retryDelaysMs[nextAttempt - 1]
            val job = launchTracked(activeScope) {
                delay(delayMs)
                if (!isGenerationActive()) return@launchTracked
                val currentJob = coroutineContext[Job]
                val isCurrent = synchronized(retryLock) {
                    retryStates[target]?.job === currentJob
                }
                if (!isCurrent) return@launchTracked
                val normRoot = watchedRoot.toAbsolutePath().normalize()
                val outcome = syncOneTarget(normRoot, target, currentIgnoreRules()) ?: return@launchTracked
                val stillCurrent = synchronized(retryLock) {
                    retryStates[target]?.job === currentJob
                }
                if (!stillCurrent || !isGenerationActive()) return@launchTracked
                if (outcome.needsRetry) {
                    scheduleRetry(target)
                } else {
                    synchronized(retryLock) {
                        if (retryStates[target]?.job === currentJob) {
                            retryStates.remove(target)
                        }
                    }
                    emitSyncGated(outcome.addedCount, outcome.updatedCount, outcome.missingHintCount)
                }
            }
            retryStates[target] = RetryState(attempt = nextAttempt, job = job)
        }
    }

    private fun emitSyncGated(added: Int, updated: Int, missingHint: Int) {
        if (added <= 0 && updated <= 0 && missingHint <= 0) return
        synchronized(commitLock) {
            if (!isGenerationActive()) return
            val now = System.currentTimeMillis()
            onSynced(
                LocalWatcherSyncEvent(
                    seq = syncSeq.incrementAndGet(),
                    addedCount = added,
                    updatedCount = updated,
                    missingHintCount = missingHint,
                    timestampMs = now,
                )
            )
        }
    }

    companion object {
        private const val MARKER_NAME = ".gamanga-local-library"
        private const val DEFAULT_DEBOUNCE_MS = 900L
        private const val DEFAULT_MAX_WAIT_MS = 5_000L
        private const val DEFAULT_SUPPRESS_TTL_MS = 4_000L
        private const val DEFAULT_STOP_DRAIN_TIMEOUT_MS = 1_500L
        private const val FULL_RESCAN_DIRTY_THRESHOLD = 24
        private val DEFAULT_RETRY_DELAYS_MS = listOf(800L, 2_000L, 4_000L, 8_000L)
        internal val RAR4_SIGNATURE = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)

        internal fun isRar4Signature(bytes: ByteArray, length: Int = bytes.size): Boolean =
            length >= RAR4_SIGNATURE.size && RAR4_SIGNATURE.indices.all { bytes[it] == RAR4_SIGNATURE[it] }

        internal fun isArchiveReadyForInspect(path: Path): Boolean {
            if (!Files.isRegularFile(path)) return false
            val size = runCatching { Files.size(path) }.getOrDefault(0L)
            if (size <= 0L) return false
            // CONSTRAINT: Skip read-only files so read-only archives are never falsely rejected;
            // on writable files, probe non-blocking write access to detect active Windows transfers.
            if (runCatching { Files.isWritable(path) }.getOrDefault(false)) {
                val canOpenWrite = runCatching {
                    FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE).use { true }
                }.getOrDefault(false)
                if (!canOpenWrite) return false
            }
            val ext = path.extension.lowercase()
            return runCatching {
                FileChannel.open(path, StandardOpenOption.READ).use { ch ->
                    when (ext) {
                        "zip", "cbz" -> hasZipEocd(ch, size)
                        "pdf" -> hasPdfEof(ch, size)
                        "rar", "cbr" -> hasRarHeader(ch, size)
                        "7z", "cb7" -> hasCompleteSevenZHeader(ch, size)
                        else -> true
                    }
                }
            }.getOrDefault(false)
        }

        private fun hasRarHeader(ch: FileChannel, size: Long): Boolean {
            if (size < 20L) return false
            val buf = ByteBuffer.allocate(8)
            ch.position(0L)
            while (buf.hasRemaining()) {
                if (ch.read(buf) <= 0) break
            }
            val arr = buf.array()
            if (buf.position() < 7) return false
            // RAR 1.5–4.x: 52 61 72 21 1A 07 00; RAR 5.x: 52 61 72 21 1A 07 01 00
            if (isRar4Signature(arr, buf.position())) return true
            return buf.position() >= 8 &&
                (0 until 6).all { arr[it] == RAR4_SIGNATURE[it] } &&
                arr[6] == 0x01.toByte() &&
                arr[7] == 0x00.toByte()
        }

        private fun hasCompleteSevenZHeader(ch: FileChannel, size: Long): Boolean {
            if (size < 32L) return false
            val buf = ByteBuffer.allocate(32).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            ch.position(0L)
            while (buf.hasRemaining()) {
                if (ch.read(buf) <= 0) break
            }
            if (buf.position() < 32) return false
            val arr = buf.array()
            val sig = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
            for (i in sig.indices) {
                if (arr[i] != sig[i]) return false
            }
            val nextHeaderOffset = buf.getLong(12)
            val nextHeaderSize = buf.getLong(20)
            if (nextHeaderOffset < 0L || nextHeaderSize < 0L) return false
            return try {
                val endOffset = Math.addExact(32L, Math.addExact(nextHeaderOffset, nextHeaderSize))
                endOffset <= size
            } catch (_: ArithmeticException) {
                false
            }
        }

        private fun hasZipEocd(ch: FileChannel, size: Long): Boolean {
            if (size < 22L) return false
            val tailLen = minOf(size, 65_557L).toInt()
            val buf = ByteBuffer.allocate(tailLen)
            ch.position(size - tailLen)
            while (buf.hasRemaining()) {
                if (ch.read(buf) <= 0) break
            }
            val arr = buf.array()
            val limit = buf.position()
            for (i in (limit - 4) downTo 0) {
                if (arr[i] == 0x50.toByte() &&
                    arr[i + 1] == 0x4B.toByte() &&
                    arr[i + 2] == 0x05.toByte() &&
                    arr[i + 3] == 0x06.toByte()
                ) {
                    return true
                }
            }
            return false
        }

        private fun hasPdfEof(ch: FileChannel, size: Long): Boolean {
            if (size < 8L) return false
            val tailLen = minOf(size, 1024L).toInt()
            val buf = ByteBuffer.allocate(tailLen)
            ch.position(size - tailLen)
            while (buf.hasRemaining()) {
                if (ch.read(buf) <= 0) break
            }
            val text = String(buf.array(), 0, buf.position(), Charsets.ISO_8859_1)
            return text.contains("%%EOF")
        }
    }
}

/**
 * 全局本机托管书库目录实时监听服务。
 */
internal object LocalLibraryWatcher {

    const val PREF_ENABLED = "local.library.watchEnabled"

    val WATCHED_PREF_KEYS: Set<String> = setOf(
        PREF_ENABLED,
        LibraryRepository.PREF_LOCAL_LIBRARY_ROOT,
        ScanIgnoreRules.PREF_SCAN_IGNORE_RULES,
        ScanIgnoreRules.PREF_SCAN_IGNORE_DEFAULT_ENABLED,
    )

    private val lock = Any()
    private val globalSeq = AtomicLong(0L)
    private val statusGeneration = AtomicLong(0L)

    @Volatile
    private var activeSession: LocalDirectoryWatcherSession? = null

    @Volatile
    private var activeRepository: LibraryRepository? = null

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _status = MutableStateFlow(LocalWatcherStatus())
    val status: StateFlow<LocalWatcherStatus> = _status.asStateFlow()

    private val _lastSyncEvent = MutableStateFlow<LocalWatcherSyncEvent?>(null)
    val lastSyncEvent: StateFlow<LocalWatcherSyncEvent?> = _lastSyncEvent.asStateFlow()

    fun isEnabled(repository: LibraryRepository): Boolean =
        repository.getPref(PREF_ENABLED) != "0"

    fun isWatchingLocalRoot(root: Path): Boolean {
        val current = _status.value
        return current.state == LocalWatcherState.RUNNING &&
            current.watchedRoot == root.toAbsolutePath().normalize()
    }

    fun isLocalRootSettled(root: Path): Boolean {
        val current = _status.value
        return current.state == LocalWatcherState.RUNNING &&
            current.initialReconciled &&
            current.watchedRoot == root.toAbsolutePath().normalize()
    }

    fun start(repository: LibraryRepository) {
        val oldSession = synchronized(lock) {
            activeRepository = repository
            val prev = activeSession
            activeSession = null
            statusGeneration.incrementAndGet()
            prev
        }
        oldSession?.stop()

        val (sessionToStart, gen) = synchronized(lock) {
            activeRepository = repository
            val nextGen = statusGeneration.incrementAndGet()
            val enabledNow = isEnabled(repository)
            _enabled.value = enabledNow
            if (!enabledNow) {
                _status.value = LocalWatcherStatus(
                    state = LocalWatcherState.STOPPED,
                    watchedRoot = LocalLibraryTransfer.localLibraryRoot(repository),
                    message = "已关闭",
                    initialReconciled = false,
                )
                return
            }
            val root = LocalLibraryTransfer.localLibraryRoot(repository)
            val session = LocalDirectoryWatcherSession(
                repository = repository,
                watchedRoot = root,
                onStatusChanged = { st ->
                    if (statusGeneration.get() == nextGen) {
                        _status.value = st
                    }
                },
                onSynced = { ev ->
                    if (statusGeneration.get() == nextGen) {
                        _lastSyncEvent.value = ev.copy(seq = globalSeq.incrementAndGet())
                    }
                },
                generationGuard = { statusGeneration.get() == nextGen },
            )
            activeSession = session
            session to nextGen
        }
        if (statusGeneration.get() == gen) {
            sessionToStart.start()
        }
    }

    fun stop() {
        val sessionToStop = synchronized(lock) {
            statusGeneration.incrementAndGet()
            val prev = activeSession
            activeSession = null
            _status.value = LocalWatcherStatus(
                state = LocalWatcherState.STOPPED,
                watchedRoot = _status.value.watchedRoot,
                initialReconciled = false,
            )
            prev
        }
        sessionToStop?.stop()
    }

    fun setEnabled(repository: LibraryRepository, enabled: Boolean) {
        repository.setPref(PREF_ENABLED, if (enabled) "1" else "0")
        reconfigureFromPrefs(repository, setOf(PREF_ENABLED))
    }

    /**
     * 按变更偏好键有界重配置本地书库监听（开关、根目录与扫描忽略规则）。
     * 停用与切换根目录复用会话代际门禁与非 EDT 阻塞排空机制。
     */
    fun reconfigureFromPrefs(repository: LibraryRepository, changedKeys: Set<String>? = null) {
        if (changedKeys != null && changedKeys.none { it in WATCHED_PREF_KEYS }) return
        val enabledNow = isEnabled(repository)
        _enabled.value = enabledNow

        val ignoreChanged = changedKeys == null ||
            ScanIgnoreRules.PREF_SCAN_IGNORE_RULES in changedKeys ||
            ScanIgnoreRules.PREF_SCAN_IGNORE_DEFAULT_ENABLED in changedKeys
        if (ignoreChanged) {
            notifyIgnoreRulesChanged(repository)
        }

        val lifecycleChanged = changedKeys == null ||
            PREF_ENABLED in changedKeys ||
            LibraryRepository.PREF_LOCAL_LIBRARY_ROOT in changedKeys
        if (!lifecycleChanged) return

        if (!enabledNow) {
            stop()
            return
        }

        val targetRoot = LocalLibraryTransfer.localLibraryRoot(repository).toAbsolutePath().normalize()
        val (alreadyMatching, hadActiveSession) = synchronized(lock) {
            val matching = activeSession != null &&
                activeRepository === repository &&
                _status.value.state == LocalWatcherState.RUNNING &&
                _status.value.watchedRoot == targetRoot
            matching to (activeSession != null)
        }
        // CONSTRAINT: 仅在明确变更监听生命周期键或已有活跃会话需要切换根目录时才启动监听，
        // 避免无关全量刷新在无头环境误拉起默认目录监听。
        if (!alreadyMatching && (changedKeys != null || hadActiveSession)) {
            start(repository)
        }
    }

    fun notifyIgnoreRulesChanged(repository: LibraryRepository) {
        synchronized(lock) {
            activeRepository = repository
            activeSession?.invalidateIgnoreRulesCache()
        }
    }

    fun suppressPath(path: Path, ttlMs: Long = 4_000L) {
        activeSession?.suppressPath(path, ttlMs)
    }

    fun <T> runPausedForRelocate(repository: LibraryRepository, block: () -> T): T {
        val (sessionToStop, shouldRestart) = synchronized(lock) {
            statusGeneration.incrementAndGet()
            val prev = activeSession
            activeSession = null
            // CONSTRAINT: 仅在迁库前确实运行着监听会话时才于迁库后恢复，避免未启动监听时被迁库隐式拉起后台线程。
            val restart = prev != null && isEnabled(repository)
            prev to restart
        }
        sessionToStop?.stop()
        return try {
            block()
        } finally {
            if (shouldRestart) {
                start(repository)
            }
        }
    }
}

private fun resolveFileTreeWatchModifier(): java.nio.file.WatchEvent.Modifier? = runCatching {
    val cls = Class.forName("com.sun.nio.file.ExtendedWatchEventModifier")
    cls.getField("FILE_TREE").get(null) as? java.nio.file.WatchEvent.Modifier
}.getOrNull()
