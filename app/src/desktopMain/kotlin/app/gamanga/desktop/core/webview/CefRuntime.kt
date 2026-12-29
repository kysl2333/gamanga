package app.gamanga.desktop.core.webview

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.SafeFileOps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.friwi.jcefmaven.CefAppBuilder
import org.cef.CefApp
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * CEF 运行时引导与生命周期管理。
 *
 * CONSTRAINT:
 * - 单线程消息循环模式：启动后必须在 EDT 上用 Swing Timer 周期泵 [CefApp.doMessageLoopWork]。
 * - OSR（离屏渲染）：`windowless_rendering_enabled = true`，画面经 paint 事件交给 Compose 绘制。
 * - [ensureStarted] 可在任意线程调用（首次下载会阻塞调用线程，UI 侧应放 IO 调度）。
 */
object CefRuntime {

    data class RemoveResult(
        val freedBytes: Long,
        val remainingBytes: Long,
        val runtimeSkipped: Boolean,
        val fullyRemoved: Boolean,
        val cacheSkipped: Boolean = false,
    )

    internal const val RUNTIME_MARKER_NAME = ".gamanga-cef-runtime"
    internal const val RUNTIME_MANIFEST_NAME = ".gamanga-cef-manifest"
    internal const val CACHE_MARKER_NAME = ".gamanga-cef-cache"

    data class CefInstallState(
        val running: Boolean = false,
        val stage: String = "",
        val error: String? = null,
    )

    private val _installState = MutableStateFlow(CefInstallState())
    val installState: StateFlow<CefInstallState> = _installState.asStateFlow()
    private val installScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val installStarting = AtomicBoolean(false)

    fun startInstallAsync(onFinished: ((Result<Unit>) -> Unit)? = null): Boolean {
        if (started.get() || !installStarting.compareAndSet(false, true)) return false
        _installState.value = CefInstallState(running = true, stage = "准备下载内核…")
        installScope.launch {
            try {
                val res = runCatching {
                    ensureStarted { stage ->
                        val label = stage.ifBlank { "准备中" }
                        _installState.value = CefInstallState(running = true, stage = "内核阶段：$label")
                    }
                }
                res.fold(
                    onSuccess = {
                        _installState.value = if (started.get()) {
                            CefInstallState(running = false, stage = "就绪")
                        } else {
                            CefInstallState(running = false, stage = "已取消")
                        }
                    },
                    onFailure = { err ->
                        _installState.value = CefInstallState(running = false, error = err.message ?: "下载或启动失败")
                    },
                )
                if (onFinished != null) {
                    try {
                        withContext(Dispatchers.Main) { onFinished(res) }
                    } catch (_: Throwable) {
                    }
                }
            } finally {
                installStarting.set(false)
            }
        }
        return true
    }

    private fun cleanupIncompleteInstall(cefDir: File) {
        if (!cefDir.isDirectory || hasNativeLib(cefDir)) return
        // CONSTRAINT: 仅清理受控空目录下载失败残留的压缩包、锁文件与半解压内容，避免误删用户手动投放的目录。
        val isTempArchive = { name: String ->
            val lower = name.lowercase()
            lower == "install.lock" || lower.endsWith(".tar.gz") || lower.endsWith(".zip") || lower.endsWith(".part")
        }
        runCatching {
            cefDir.listFiles()?.forEach { child ->
                if (isTempArchive(child.name)) {
                    child.delete()
                }
            }
            if (cefDir.listFiles()?.isEmpty() == true) {
                cefDir.delete()
            }
        }
        invalidateSizeCache()
    }

    private val started = AtomicBoolean(false)
    private val shutdownRequested = AtomicBoolean(false)
    @Volatile
    private var startupProxySpec: String = ""
    @Volatile
    private var pump: Timer? = null

    data class DiagnosticSnapshot(
        val installed: Boolean,
        val started: Boolean,
        val startupStage: String,
        val rootDir: String,
        val pureAsciiPath: Boolean,
        val startupProxySpec: String,
        val currentProxySpec: String,
        val proxyDrifted: Boolean,
        val runtimeBytes: Long,
        val cacheBytes: Long,
    )

    private fun safeDirBytes(dir: File): Long {
        if (!dir.isDirectory) return 0L
        return runCatching {
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
    }

    /** 零副作用只读状态快照（绝不触发下载或启动 CEF）。 */
    fun diagnosticStatus(): DiagnosticSnapshot {
        val root = cefRootDir()
        val curProxy = app.gamanga.desktop.source.Http.currentProxy()
        val curSpec = if (curProxy.enabled && !curProxy.host.isNullOrBlank() && curProxy.port in 1..65535) {
            val scheme = if (curProxy.protocol == "SOCKS5") "socks5" else "http"
            "$scheme://${curProxy.host}:${curProxy.port}"
        } else {
            ""
        }
        val startedNow = started.get()
        return DiagnosticSnapshot(
            installed = startedNow || hasNativeLib(root),
            started = startedNow,
            startupStage = startupStage,
            rootDir = root.absolutePath,
            pureAsciiPath = root.absolutePath.none { it.code > 0x7F },
            startupProxySpec = startupProxySpec,
            currentProxySpec = curSpec,
            proxyDrifted = startedNow && startupProxySpec != curSpec,
            runtimeBytes = safeDirBytes(root),
            cacheBytes = safeDirBytes(cacheDir()),
        )
    }

    /** 通知后台启动协程在退出阶段及时中止，避免悬挂或启动后无人回收。 */
    fun requestShutdown() {
        shutdownRequested.set(true)
    }

    // CONSTRAINT: 必须拆分为 starting/started 两态并用受锁保护的可重置 readyLatch 同步；
    // 若仅用一次性 latch 或无锁替换，首次启动失败后下次重试会被已归零的旧 latch 立刻放行导致并发假失败。
    private val startLock = Any()
    private val starting = AtomicBoolean(false)
    @Volatile
    private var readyLatch = java.util.concurrent.CountDownLatch(1)

    // CONSTRAINT: ensureStarted 必须等待启动期内核搬迁结束，否则会用未搬完或非 ASCII 路径初始化原生库导致原生崩溃。
    private val migrationStarted = AtomicBoolean(false)
    @Volatile
    private var migrationDone = java.util.concurrent.CountDownLatch(1)

    @Volatile
    var startupStage: String = "未启动"
        private set

    val isStarted: Boolean get() = started.get()

    /** 检测当前受控目录下是否已安装可用的 JCEF 原生内核（仅检查原生库文件，不触发下载或启动）。 */
    fun isRuntimeInstalled(): Boolean = isStarted || hasNativeLib(cefRootDir())

    /** 幂等启动。首次调用会阻塞下载原生库；[progress] 收到阶段名（供 UI 展示）。 */
    fun ensureStarted(progress: (String) -> Unit = {}) {
        if (started.get()) return
        // CONSTRAINT: 冷启动跳过预热时，首次按需激活浏览器仍须先完成非 ASCII 路径搬迁。
        if (!migrateBundledRuntimeOnStartup() && !migrationDone.await(0, java.util.concurrent.TimeUnit.SECONDS)) {
            error("浏览器内核搬迁尚未完成或已超时，请稍后重试")
        }
        val waitLatch: java.util.concurrent.CountDownLatch?
        val attemptLatch: java.util.concurrent.CountDownLatch?
        synchronized(startLock) {
            if (started.get()) return
            if (starting.compareAndSet(false, true)) {
                attemptLatch = java.util.concurrent.CountDownLatch(1)
                readyLatch = attemptLatch
                waitLatch = null
            } else {
                attemptLatch = null
                waitLatch = readyLatch
            }
        }
        if (waitLatch != null) {
            waitLatch.await(180, java.util.concurrent.TimeUnit.SECONDS)
            if (!started.get()) error("浏览器引擎启动失败：$startupStage")
            return
        }
        checkNotNull(attemptLatch)
        val cefDir = cefRootDir()
        val cefDirWasEmptyOrMissing = !cefDir.exists() || cefDir.listFiles()?.isEmpty() == true
        try {
            startupStage = "启动中"
            val builder = CefAppBuilder()
            builder.setProgressHandler { stage, _ ->
                val name = stage.name
                _installState.value = CefInstallState(running = true, stage = "内核阶段：$name")
                progress(name)
            }
            // CONSTRAINT: setInstallDir 遇到部分已存在目录/联结形态时可能抛 IOException，保留 runCatching 回退原生默认行为。
            AppLog.i("Cef", "CEF 目录=${cefDir.absolutePath}（存在=${cefDir.isDirectory}，非ASCII=${containsNonAscii(cefDir.absolutePath)}）")
            runCatching { builder.setInstallDir(cefDir) }
                .onFailure { AppLog.w("Cef", "setInstallDir 失败，回退 jcefmaven 默认（cwd/jcef-bundle）", it) }
            // CONSTRAINT: OSR 宿主是移到屏幕外的隐藏 JFrame，必须关闭 CalculateNativeWinOcclusion 及后台节流，
            // 否则 Windows 会将其判为遮挡，导致 setTimeout/rAF 冻结、异步渲染漫画页永远转圈。
            // 不要启用 --enable-logging，否则 Windows 上 Chromium 会为子进程弹出黑色控制台窗口。
            builder.addJcefArgs(
                "--disable-extensions",
                "--enable-smooth-scrolling",
                "--disable-background-timer-throttling",
                "--disable-backgrounding-occluded-windows",
                "--disable-renderer-backgrounding",
                "--disable-features=CalculateNativeWinOcclusion,IntensiveWakeUpThrottling," +
                    "TimerThrottlingForHiddenFrames,StopLoadingInBackground"
            )
            builder.getCefSettings().apply {
                windowless_rendering_enabled = true
                // ColorType 构造参数顺序为 (alpha, red, green, blue)
                background_color = ColorType(255, 255, 255, 255)
                // CONSTRAINT: 必须显式设置 cache_path 与 persist_session_cookies，否则登录态 cookie 仅存内存、重启即丢失。
                val cache = cacheDir().apply { mkdirs() }
                writeCacheMarker(cache)
                cache_path = cache.absolutePath
                persist_session_cookies = true
                runCatching {
                    val logDir = app.gamanga.desktop.core.AppPaths.defaultLogDir().toFile().apply { mkdirs() }
                    val cefLog = File(logDir, "cef.log")
                    if (cefLog.length() > 5L * 1024 * 1024) cefLog.delete()
                    log_file = cefLog.absolutePath
                    log_severity = org.cef.CefSettings.LogSeverity.LOGSEVERITY_WARNING
                }
            }
            // CONSTRAINT: OSR 离屏渲染每帧均需通过 OnPaint 将像素回读到 CPU 内存再交给 Compose/Skia 上传；
            // 若在 Chromium 侧额外开启 GPU 合成会导致「GPU 渲染 → 阻塞回读内存 → GLCanvas 上传 → Skia 二次上传」的重复 GPU 拷贝，
            // 滑动网页时核显占用飙升至 40%+ 且在 VRR/G-Sync 屏上引起明暗闪烁。默认禁用 Chromium 侧 GPU 合成以大幅降 GPU 占用。
            val requestGpuCompositing = System.getProperty("gamanga.cef.gpuCompositing") == "1" ||
                System.getenv("GAMANGA_CEF_GPU_COMPOSITING") == "1"
            if (!requestGpuCompositing) {
                builder.addJcefArgs("--disable-gpu-compositing")
            }
            if (System.getProperty("gamanga.compat") == "1" || System.getenv("GAMANGA_COMPAT") == "1") {
                if (requestGpuCompositing) builder.addJcefArgs("--disable-gpu-compositing")
                startupStage = "兼容模式"
            }
            // CONSTRAINT: CEF 网络栈独立于原生 HttpClient，代理只能在 CefApp 启动参数注入（修改后需重启生效）。
            val proxy = app.gamanga.desktop.source.Http.currentProxy()
            val proxySpec = if (proxy.enabled && !proxy.host.isNullOrBlank() && proxy.port in 1..65535) {
                val scheme = if (proxy.protocol == "SOCKS5") "socks5" else "http"
                "$scheme://${proxy.host}:${proxy.port}"
            } else {
                ""
            }
            startupProxySpec = proxySpec
            if (proxySpec.isNotEmpty()) {
                builder.addJcefArgs("--proxy-server=$proxySpec")
                startupStage = "启动中（代理 $proxySpec）"
            }
            if (shutdownRequested.get()) {
                startupStage = "已取消"
                _installState.value = CefInstallState(running = false, stage = "已取消")
                return
            }
            startupStage = "启动中"
            val startedAt = System.currentTimeMillis()
            builder.build()
            if (shutdownRequested.get()) {
                runCatching { CefApp.getInstance().dispose() }
                startupStage = "已取消"
                _installState.value = CefInstallState(running = false, stage = "已取消")
                return
            }
            val managedDefaults = defaultAsciiCandidates() + File(appHomeDir(), "jcef-bundle")
            if (cefDirWasEmptyOrMissing || isManagedDefaultDir(cefDir, managedDefaults)) {
                writeRuntimeOwnership(cefDir, overwriteManifest = true)
            }
            invalidateSizeCache()
            startupStage = "就绪"
            _installState.value = CefInstallState(running = false, stage = "就绪")
            started.set(true)
            AppLog.i("Cef", "就绪（${System.currentTimeMillis() - startedAt}ms）内核=${bundleDir().absolutePath}")
            startMessagePump()
        } catch (t: Throwable) {
            val managedDefaults = defaultAsciiCandidates() + File(appHomeDir(), "jcef-bundle")
            if (cefDirWasEmptyOrMissing && isManagedDefaultDir(cefDir, managedDefaults)) {
                cleanupIncompleteInstall(cefDir)
            }
            startupStage = "失败：${t.message ?: t::class.simpleName}"
            _installState.value = CefInstallState(running = false, error = t.message ?: t::class.simpleName)
            AppLog.w("Cef", "CEF 启动失败：stage=$startupStage", t)
            throw t
        } finally {
            starting.set(false)
            attemptLatch.countDown()
        }
    }

    private val activeHosts = java.util.concurrent.atomic.AtomicInteger(0)
    private val visibleHosts = java.util.concurrent.atomic.AtomicInteger(0)
    private val immediatePumpQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var lastPumpSoonNanos: Long = System.nanoTime() - 100_000_000L
    @Volatile
    private var lastInputActivityNanos: Long = System.nanoTime() - 2_000_000_000L

    internal fun onHostCreated(visible: Boolean = false) {
        activeHosts.incrementAndGet()
        if (visible) {
            visibleHosts.incrementAndGet()
            lastInputActivityNanos = System.nanoTime()
        }
    }

    internal fun onHostClosed(visible: Boolean = false) {
        activeHosts.updateAndGet { (it - 1).coerceAtLeast(0) }
        if (visible) visibleHosts.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    /** 输入事件到达后按 8ms 节流合并投递一次 CEF 消息泵，兼顾滚轮/按键低延迟与避免高频事件打满 EDT。 */
    internal fun pumpSoon() {
        if (!started.get()) return
        val now = System.nanoTime()
        lastInputActivityNanos = now
        if (now - lastPumpSoonNanos < 8_000_000L) return
        if (!immediatePumpQueued.compareAndSet(false, true)) return
        lastPumpSoonNanos = now
        SwingUtilities.invokeLater {
            immediatePumpQueued.set(false)
            if (started.get()) pumpMessageLoopWorkOnce(pump)
        }
    }

    private fun pumpMessageLoopWorkOnce(timer: Timer?) {
        // CONSTRAINT: 退出阶段 CefApp 可能早于 Swing Timer 终止，捕获 IllegalStateException 后立即停泵避免 EDT 刷屏。
        try {
            CefApp.getInstance().doMessageLoopWork(0L)
        } catch (e: IllegalStateException) {
            AppLog.i("Cef", "CefApp 已终止，停止消息泵")
            timer?.stop()
            pump = null
        } catch (e: Throwable) {
            AppLog.w("Cef", "消息泵异常", e)
        }
    }

    private fun startMessagePump() {
        val start = Runnable {
            if (!started.get()) return@Runnable
            var timer: Timer? = null
            timer = Timer(16) {
                val now = System.nanoTime()
                val recentlyActive = (now - lastInputActivityNanos) < 1_500_000_000L
                val desiredDelay = when {
                    visibleHosts.get() > 0 && recentlyActive -> 16
                    visibleHosts.get() > 0 -> 33
                    activeHosts.get() > 0 -> 24
                    else -> 250
                }
                timer?.let { t ->
                    if (t.delay != desiredDelay) t.delay = desiredDelay
                }
                pumpMessageLoopWorkOnce(timer)
            }
            pump = timer
            timer.start()
        }
        if (SwingUtilities.isEventDispatchThread()) start.run() else SwingUtilities.invokeLater(start)
    }

    /**
     * 程序根目录。
     *
     * CONSTRAINT: jpackage 打包后的 exe 双击启动时 `user.dir` 是继承来的工作目录而非 exe 目录，
     * 必须优先读取 `jpackage.app-path` 反推；开发态无此属性时退回 `user.dir`。
     */
    private fun appHomeDir(): File {
        System.getProperty("jpackage.app-path")?.takeIf { it.isNotBlank() }?.let { path ->
            File(path).parentFile?.let { return it }
        }
        return File(System.getProperty("user.dir"))
    }

    private fun defaultAsciiCandidates(): List<File> = listOfNotNull(
        PluginPaths.browserDir(),
        System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }?.let { File(it, "Gamanga/cef-root") },
        System.getenv("ProgramData")?.takeIf { it.isNotBlank() }?.let { File(it, "Gamanga/cef-root") },
    ).distinctBy { it.absolutePath.lowercase() }

    fun cefRootDir(): File = resolveCefRootDir(
        explicitDir = System.getProperty("gamanga.cef.dir"),
        appHome = appHomeDir(),
        envCandidates = defaultAsciiCandidates(),
    )

    /**
     * 选择 CEF 运行时目录。
     *
     * CONSTRAINT: Windows 上 CEF 对非 ASCII 路径易原生崩溃（无 Java 堆栈）。
     * 优先级：显式属性 > 程序目录纯 ASCII 且已有有效内核 > 已存在有效内核的纯 ASCII 候选 > 首个可写纯 ASCII 候选 > 兜底。
     */
    internal fun resolveCefRootDir(
        explicitDir: String?,
        appHome: File,
        envCandidates: List<File>,
        canWrite: (File) -> Boolean = ::isWritableDirCandidate,
    ): File {
        explicitDir?.takeIf { it.isNotBlank() }?.let { return File(it) }

        val bundled = File(appHome, "jcef-bundle")
        if (hasNativeLib(bundled) && !containsNonAscii(bundled.absolutePath)) return bundled

        val asciiCandidates = envCandidates.filter { !containsNonAscii(it.absolutePath) }
        asciiCandidates.firstOrNull { hasNativeLib(it) }?.let { return it }
        asciiCandidates.firstOrNull { canWrite(it) }?.let { return it }
        return asciiCandidates.firstOrNull() ?: bundled
    }

    /** 判断路径是否包含非 ASCII 字符。 */
    internal fun containsNonAscii(path: String): Boolean = path.any { it.code > 0x7F }

    /**
     * 判断路径是否为符号链接或 Windows NTFS 目录联结（Junction）。
     *
     * CONSTRAINT: Windows 上 `mklink /J` 创建的目录联结在 JDK 中 `isSymbolicLink` 可能返回 false，
     * 必须联合检查 `BasicFileAttributes.isOther` 与 `toRealPath()` 规范路径差异，防止搬迁或删除误伤开发联结。
     */
    internal fun isLinkOrJunction(dir: File): Boolean = SafeFileOps.isLinkOrJunction(dir.toPath())

    /** 检查候选目录或其首个已存在祖先目录是否具备写权限（通过真实探针文件验证）。 */
    internal fun isWritableDirCandidate(dir: File): Boolean {
        var probeParent: File? = dir.absoluteFile
        while (probeParent != null && !probeParent.exists()) {
            probeParent = probeParent.parentFile
        }
        if (probeParent == null || !probeParent.isDirectory) return false
        val probe = File(probeParent, ".gamanga-write-probe-${UUID.randomUUID()}")
        return try {
            if (!probe.createNewFile()) false
            else {
                probe.delete()
                true
            }
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { if (probe.exists()) probe.delete() }
        }
    }

    /** CEF 运行时实际所在目录（含 libcef.dll 的目录本身）。 */
    fun bundleDir(): File = cefRootDir()

    /** CEF 的磁盘缓存目录（cookie / GPU cache 等运行时数据）。 */
    fun cacheDir(): File = File(
        System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),
        "Gamanga/cef-cache",
    )

    /**
     * 完整版处于非 ASCII 目录时，启动即把随包内核搬迁到纯 ASCII 目录。
     *
     * @return true 表示本次实际完成了内核搬迁。
     */
    fun migrateBundledRuntimeOnStartup(): Boolean {
        val currentLatch = migrationDone
        if (!migrationStarted.compareAndSet(false, true)) {
            return runCatching { currentLatch.await(60, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(false)
        }
        val myLatch = java.util.concurrent.CountDownLatch(1)
        migrationDone = myLatch
        var resetForRetry = false
        return try {
            val bundled = File(appHomeDir(), "jcef-bundle")
            val target = cefRootDir()
            val ok = migrateBundledRuntime(bundled, target)
            if (!ok && isCompleteBundledDir(bundled) && !isCompleteBundledDir(target) && containsNonAscii(bundled.absolutePath)) {
                resetForRetry = true
            }
            ok
        } catch (t: Throwable) {
            resetForRetry = true
            throw t
        } finally {
            myLatch.countDown()
            if (resetForRetry) {
                migrationStarted.set(false)
            }
        }
    }

    /** 校验完整版随包浏览器目录是否包含原生库与打包元信息（install.lock / build_meta.json）。 */
    internal fun isCompleteBundledDir(dir: File): Boolean =
        hasNativeLib(dir) &&
            File(dir, "install.lock").isFile &&
            File(dir, "build_meta.json").isFile

    /**
     * 安全搬迁内核：同盘优先原子移动；跨盘/原子移动失败时先复制到同级临时目录并校验文件完整，
     * 再切换为目标目录，仅在目标完整就位后才清理源目录。中途失败会清理临时目录，保证可重试。
     */
    internal fun migrateBundledRuntime(
        bundled: File,
        target: File,
        forceCopyFallback: Boolean = false,
    ): Boolean {
        if (!isCompleteBundledDir(bundled) && !hasNativeLib(bundled)) return false
        if (!containsNonAscii(bundled.absolutePath)) return false
        if (isLinkOrJunction(bundled)) {
            AppLog.i("Cef", "内核是符号链接或目录联结，跳过搬迁：${bundled.absolutePath}")
            return false
        }
        if (target.absolutePath.equals(bundled.absolutePath, ignoreCase = true)) return false
        if (containsNonAscii(target.absolutePath)) {
            AppLog.w("Cef", "目标目录仍含非 ASCII 字符，跳过搬迁：${target.absolutePath}")
            return false
        }
        if (hasNativeLib(target)) return false
        if (target.exists() && target.listFiles()?.isNotEmpty() == true) {
            AppLog.w("Cef", "目标目录非空且不含有效内核，跳过搬迁以保护现有文件：${target.absolutePath}")
            return false
        }
        if (!isWritableDirCandidate(target)) {
            AppLog.w("Cef", "目标目录不可写，跳过搬迁：${target.absolutePath}")
            return false
        }

        val targetParent = target.absoluteFile.parentFile ?: return false
        val staging = File(targetParent, "${target.name}.migrating")
        return runCatching {
            AppLog.i("Cef", "内核搬迁开始：${bundled.absolutePath} → ${target.absolutePath}")
            targetParent.mkdirs()
            if (target.exists() && target.listFiles()?.isEmpty() == true) {
                target.delete()
            }

            var movedAtomically = false
            if (!forceCopyFallback) {
                movedAtomically = runCatching {
                    Files.move(bundled.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    hasNativeLib(target)
                }.onFailure {
                    AppLog.w("Cef", "原子移动失败，改用暂存复制并校验后切换", it)
                }.getOrDefault(false)
            }

            if (!movedAtomically) {
                val stagingBoundary = targetParent.toPath()
                val sourceBoundary = bundled.absoluteFile.parentFile?.toPath()
                if (staging.exists()) {
                    SafeFileOps.deleteTreeSafelyNoFollow(staging.toPath(), boundaryRoot = stagingBoundary)
                }
                try {
                    val copied = SafeFileOps.copyTreeSafelyNoFollow(bundled.toPath(), staging.toPath())
                    if (!copied || !verifyCopiedTree(bundled, staging)) {
                        error("内核复制到暂存目录后完整性校验未通过")
                    }
                    try {
                        Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    } catch (_: Throwable) {
                        Files.move(staging.toPath(), target.toPath())
                    }
                    if (!hasNativeLib(target)) {
                        error("切换后目标目录缺少 CEF 原生库")
                    }
                } finally {
                    if (staging.exists()) {
                        runCatching {
                            SafeFileOps.deleteTreeSafelyNoFollow(staging.toPath(), boundaryRoot = stagingBoundary)
                        }
                    }
                }
                val cleanedSource = runCatching {
                    SafeFileOps.deleteTreeSafelyNoFollow(bundled.toPath(), boundaryRoot = sourceBoundary)
                }.getOrDefault(false)
                if (!cleanedSource && bundled.exists()) {
                    AppLog.w("Cef", "目标内核已就位，但原内核目录未能完全清理：${bundled.absolutePath}")
                }
            }

            writeRuntimeOwnership(target, overwriteManifest = true)
            invalidateSizeCache()
            AppLog.i("Cef", "内核搬迁完成：${target.absolutePath}")
            true
        }.onFailure {
            AppLog.w("Cef", "内核搬迁失败，保留原内核并保持可重试状态", it)
        }.getOrDefault(false)
    }

    /** 校验目标目录完整包含源目录的全部常规文件且字节数一致，并存在 CEF 原生库。 */
    internal fun verifyCopiedTree(source: File, copied: File): Boolean {
        if (!hasNativeLib(copied)) return false
        val sourceRoot = source.toPath().toAbsolutePath().normalize()
        for (srcFile in source.walkTopDown().filter { it.isFile }) {
            val rel = sourceRoot.relativize(srcFile.toPath().toAbsolutePath().normalize())
            val dstFile = copied.toPath().resolve(rel).toFile()
            if (!dstFile.isFile || dstFile.length() != srcFile.length()) {
                return false
            }
        }
        return true
    }

    /** 判断目录内是否包含 CEF 核心原生库（支持根目录本身为开发联结，但绝不跟随目录内嵌套的符号链接或目录联结）。 */
    internal fun hasNativeLib(dir: File): Boolean {
        val abs = dir.toPath().toAbsolutePath().normalize()
        if (!Files.exists(abs, LinkOption.NOFOLLOW_LINKS)) return false
        val scanRoot = if (SafeFileOps.isLinkOrJunction(abs)) {
            runCatching { abs.toRealPath() }.getOrNull() ?: return false
        } else {
            abs
        }
        if (!Files.isDirectory(scanRoot, LinkOption.NOFOLLOW_LINKS)) return false
        return SafeFileOps.listRegularRelativePathsNoFollow(scanRoot).any { rel ->
            val name = rel.substringAfterLast('/')
            val matchesName = name.equals("libcef.dll", true) ||
                name == "libcef.so" ||
                name == "Chromium Embedded Framework"
            matchesName && runCatching { Files.size(scanRoot.resolve(rel)) > 0L }.getOrDefault(false)
        }
    }

    /** 递归统计目录内真实载荷占用（不跟随重解析点，排除内部归属元数据文件）；目录不存在返回 0。 */
    internal fun directoryBytes(dir: File): Long {
        val abs = dir.toPath().toAbsolutePath().normalize()
        val total = SafeFileOps.directoryBytesNoFollow(abs)
        if (total <= 0L) return 0L
        val metaBytes = listOf(RUNTIME_MARKER_NAME, RUNTIME_MANIFEST_NAME, CACHE_MARKER_NAME).sumOf { name ->
            val f = abs.resolve(name)
            if (Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) && !SafeFileOps.isLinkOrJunction(f)) {
                runCatching { Files.size(f) }.getOrDefault(0L)
            } else {
                0L
            }
        }
        return (total - metaBytes).coerceAtLeast(0L)
    }

    private val sizeCacheEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var cachedRuntimeBytes: Long = -1L
    @Volatile private var cachedCacheBytes: Long = -1L

    fun cachedTotalBytesOrNull(): Long? {
        val rt = cachedRuntimeBytes
        val cache = cachedCacheBytes
        return if (rt >= 0L && cache >= 0L) rt + cache else null
    }

    fun invalidateSizeCache() {
        sizeCacheEpoch.incrementAndGet()
        cachedRuntimeBytes = -1L
        cachedCacheBytes = -1L
    }

    fun runtimeBytes(): Long {
        val epoch = sizeCacheEpoch.get()
        val dir = cefRootDir()
        val bytes = if (isLinkOrJunction(dir)) {
            val real = runCatching { dir.toPath().toRealPath().toFile() }.getOrNull()
            if (real != null) directoryBytes(real) else 0L
        } else {
            directoryBytes(dir)
        }
        if (sizeCacheEpoch.get() == epoch) cachedRuntimeBytes = bytes
        return bytes
    }

    fun cacheBytes(): Long {
        val epoch = sizeCacheEpoch.get()
        val bytes = directoryBytes(cacheDir())
        if (sizeCacheEpoch.get() == epoch) cachedCacheBytes = bytes
        return bytes
    }

    private fun isManagedDefaultDir(dir: File, managedDefaultRoots: List<File>): Boolean {
        val norm = dir.absoluteFile.toPath().normalize().toString()
        return managedDefaultRoots.any {
            it.absoluteFile.toPath().normalize().toString().equals(norm, ignoreCase = true)
        }
    }

    /** 为受控 CEF 运行时目录写入归属标记与文件清单；受控安装/搬迁完成时可传 [overwriteManifest] 刷新清单。 */
    internal fun writeRuntimeOwnership(dir: File, overwriteManifest: Boolean = false) {
        val abs = dir.toPath().toAbsolutePath().normalize()
        if (!Files.isDirectory(abs, LinkOption.NOFOLLOW_LINKS) || SafeFileOps.isLinkOrJunction(abs)) return
        runCatching {
            val marker = abs.resolve(RUNTIME_MARKER_NAME)
            if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
                Files.writeString(marker, "Gamanga CEF runtime root\n")
            }
            val manifest = abs.resolve(RUNTIME_MANIFEST_NAME)
            if (overwriteManifest || !Files.exists(manifest, LinkOption.NOFOLLOW_LINKS)) {
                val entries = SafeFileOps.listRegularRelativePathsNoFollow(abs)
                    .filterNot { it == RUNTIME_MANIFEST_NAME || it == RUNTIME_MARKER_NAME }
                    .sorted()
                if (entries.isNotEmpty()) {
                    Files.writeString(manifest, entries.joinToString("\n") + "\n")
                }
            }
        }.onFailure { AppLog.w("Cef", "写入 CEF 归属清单失败：${dir.absolutePath}", it) }
    }

    internal fun writeCacheMarker(dir: File) {
        val abs = dir.toPath().toAbsolutePath().normalize()
        if (!Files.isDirectory(abs, LinkOption.NOFOLLOW_LINKS) || SafeFileOps.isLinkOrJunction(abs)) return
        runCatching {
            val marker = abs.resolve(CACHE_MARKER_NAME)
            if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
                Files.writeString(marker, "Gamanga CEF cache root\n")
            }
        }.onFailure { AppLog.w("Cef", "写入 CEF 缓存标记失败：${dir.absolutePath}", it) }
    }

    internal fun readRuntimeManifest(dir: File): Set<String>? {
        val abs = dir.toPath().toAbsolutePath().normalize()
        val manifest = abs.resolve(RUNTIME_MANIFEST_NAME)
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) return null
        return runCatching {
            val lines = Files.readAllLines(manifest)
                .map { it.trim().replace('\\', '/') }
                .filter { it.isNotEmpty() && !it.startsWith("/") && !it.split('/').contains("..") }
                .toMutableSet()
            lines += RUNTIME_MANIFEST_NAME
            lines += RUNTIME_MARKER_NAME
            lines.toSet()
        }.getOrNull()
    }

    /**
     * 校验待移除的内核目录归属：仅放行受控默认目录或带应用归属标记/安装清单的目录，
     * 仅凭目录内出现 `libcef.dll` 不再授予整树删除权限，防止误删混合自定义目录。
     */
    internal fun isOwnedRuntimeDir(dir: File, managedDefaultRoots: List<File>): Boolean {
        val abs = dir.absoluteFile
        if (abs.parentFile == null) return false // 拒绝任何盘符根目录
        if (isLinkOrJunction(abs)) return false // 拒绝递归删除符号链接或目录联结
        if (isManagedDefaultDir(abs, managedDefaultRoots)) return true
        val absPath = abs.toPath().toAbsolutePath().normalize()
        return Files.isRegularFile(absPath.resolve(RUNTIME_MARKER_NAME), LinkOption.NOFOLLOW_LINKS) ||
            Files.isRegularFile(absPath.resolve(RUNTIME_MANIFEST_NAME), LinkOption.NOFOLLOW_LINKS)
    }

    /**
     * 校验待移除的 CEF 缓存目录归属，拒绝盘符根目录、符号链接/目录联结及未登记目录。
     */
    internal fun isOwnedCacheDir(dir: File, managedCacheRoots: List<File>): Boolean {
        val abs = dir.absoluteFile
        if (abs.parentFile == null) return false
        if (isLinkOrJunction(abs)) return false
        if (isManagedDefaultDir(abs, managedCacheRoots)) return true
        val absPath = abs.toPath().toAbsolutePath().normalize()
        return Files.isRegularFile(absPath.resolve(CACHE_MARKER_NAME), LinkOption.NOFOLLOW_LINKS)
    }

    /** 统一两个设置入口的内核移除结果提示文案，避免跳过受保护目录时误报已移除。 */
    fun formatRemoveFeedback(
        result: RemoveResult,
        formatBytes: (Long) -> String,
    ): Pair<String, Boolean> = when {
        result.runtimeSkipped && result.cacheSkipped ->
            "已跳过非受控或联结形态的内核与缓存目录（未删除任何文件）；请手动确认后清理。" to true
        result.runtimeSkipped ->
            "已清理缓存（释放 ${formatBytes(result.freedBytes)}），但跳过非受控或联结形态的自定义内核目录；请手动确认后清理。" to true
        result.cacheSkipped ->
            "已处理内核目录（释放 ${formatBytes(result.freedBytes)}），但跳过非受控或联结形态的缓存目录；请手动确认后清理。" to true
        !result.fullyRemoved || result.remainingBytes > 0L ->
            "已释放 ${formatBytes(result.freedBytes)}，仍有 ${formatBytes(result.remainingBytes)} 未能删除（可能正被进程占用或包含受保护链接）；请关闭并重启应用后再试。" to true
        else ->
            "已移除浏览器内核与缓存（释放 ${formatBytes(result.freedBytes)}）。" to false
    }

    internal fun defaultCacheRoots(): List<File> = listOf(
        File(
            System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),
            "Gamanga/cef-cache",
        ),
    )

    /**
     * 移除浏览器内核与运行时缓存（设置页「移除内核」调用）。
     *
     * 只删归属受控的 [cefRootDir] 与 [cacheDir]，不碰数据库、封面、下载，且绝不跟随嵌套重解析点。
     * 返回真实磁盘差值与残留量；运行中 DLL 被占用导致删除不全时如实上报。
     */
    fun removeRuntime(): RemoveResult = removeRuntimeFor(
        runtimeDir = cefRootDir(),
        cache = cacheDir(),
        managedDefaultRoots = defaultAsciiCandidates() + File(appHomeDir(), "jcef-bundle"),
        managedCacheRoots = defaultCacheRoots(),
    ).also { invalidateSizeCache() }

    internal fun removeRuntimeFor(
        runtimeDir: File,
        cache: File,
        managedDefaultRoots: List<File>,
        managedCacheRoots: List<File>,
    ): RemoveResult {
        val runtimeOwned = isOwnedRuntimeDir(runtimeDir, managedDefaultRoots)
        val cacheOwned = isOwnedCacheDir(cache, managedCacheRoots)
        return removeRuntimeDirs(runtimeDir, cache, runtimeOwned = runtimeOwned, cacheOwned = cacheOwned)
    }

    internal fun removeRuntimeDirs(
        runtimeDir: File,
        cacheDir: File,
        runtimeOwned: Boolean,
        cacheOwned: Boolean = true,
    ): RemoveResult {
        val runtimeManifest = if (runtimeOwned && runtimeDir.exists()) readRuntimeManifest(runtimeDir) else null
        val runtimeBefore = if (runtimeOwned) {
            SafeFileOps.directoryBytesNoFollow(runtimeDir.toPath(), runtimeManifest)
        } else {
            0L
        }
        val cacheBefore = if (cacheOwned) SafeFileOps.directoryBytesNoFollow(cacheDir.toPath()) else 0L
        var runtimeSkipped = false
        var cacheSkipped = false
        var runtimeDeleteOk = true
        var cacheDeleteOk = true

        if (runtimeDir.exists()) {
            if (runtimeOwned && !isLinkOrJunction(runtimeDir)) {
                runtimeDeleteOk = runCatching {
                    SafeFileOps.deleteTreeSafelyNoFollow(
                        target = runtimeDir.toPath(),
                        allowedRelativePaths = runtimeManifest,
                    )
                }.onFailure { AppLog.w("Cef", "删除内核目录异常", it) }.getOrDefault(false)
                if (!runtimeDeleteOk) {
                    AppLog.w("Cef", "内核目录未能完全删除（可能正被进程占用或含嵌套链接）：${runtimeDir.absolutePath}")
                }
            } else {
                runtimeSkipped = true
                AppLog.w("Cef", "跳过非受控或联结形态的内核目录删除：${runtimeDir.absolutePath}")
            }
        }

        if (cacheDir.exists()) {
            if (cacheOwned && !isLinkOrJunction(cacheDir)) {
                cacheDeleteOk = runCatching {
                    SafeFileOps.deleteTreeSafelyNoFollow(cacheDir.toPath())
                }.onFailure { AppLog.w("Cef", "删除内核缓存异常", it) }.getOrDefault(false)
                if (!cacheDeleteOk) {
                    AppLog.w("Cef", "内核缓存未能完全删除（可能正被进程占用或含嵌套链接）：${cacheDir.absolutePath}")
                }
            } else {
                cacheSkipped = true
                AppLog.w("Cef", "跳过非受控或联结形态的内核缓存删除：${cacheDir.absolutePath}")
            }
        }

        val runtimeAfter = if (runtimeOwned) {
            SafeFileOps.directoryBytesNoFollow(runtimeDir.toPath(), runtimeManifest)
        } else {
            0L
        }
        val cacheAfter = if (cacheOwned) SafeFileOps.directoryBytesNoFollow(cacheDir.toPath()) else 0L
        val freed = ((runtimeBefore + cacheBefore) - (runtimeAfter + cacheAfter)).coerceAtLeast(0L)
        val remaining = runtimeAfter + cacheAfter
        val untrackedNativeRemains = runtimeManifest != null && hasNativeLib(runtimeDir)
        val runtimeDone = !runtimeSkipped && runtimeDeleteOk && runtimeAfter == 0L && !untrackedNativeRemains &&
            (runtimeManifest != null || !runtimeDir.exists())
        val cacheDone = !cacheSkipped && cacheDeleteOk && cacheAfter == 0L && !cacheDir.exists()
        val fullyRemoved = runtimeDone && cacheDone

        AppLog.i(
            "Cef",
            "移除内核结束：释放=${freed / 1024 / 1024}MB，残留=${remaining / 1024 / 1024}MB，跳过内核=$runtimeSkipped，跳过缓存=$cacheSkipped，完全移除=$fullyRemoved",
        )
        return RemoveResult(
            freedBytes = freed,
            remainingBytes = remaining,
            runtimeSkipped = runtimeSkipped,
            fullyRemoved = fullyRemoved,
            cacheSkipped = cacheSkipped,
        )
    }

    fun warmUpIfDownloaded() {
        if (isStarted) return
        val dir = bundleDir()
        if (!hasNativeLib(dir)) return
        AppLog.i("Cef", "预热：内核已存在，后台启动")
        runCatching { ensureStarted() }
            .onFailure { AppLog.w("Cef", "预热失败（点开浏览器时会重试一次）", it) }
    }

    /** 停泵并关闭 CEF（进程退出/测试收尾用）。 */
    fun dispose() {
        if (!started.getAndSet(false)) return
        runCatching { app.gamanga.desktop.source.BrowserProbe.closeAllSessions() }
        val shutdownAction = Runnable {
            runCatching { pump?.stop() }
            pump = null
            runCatching { CefApp.getInstance().dispose() }
            runCatching { JcefWebViewHost.shutdownFallbackCloseExecutor() }
        }
        // CONSTRAINT: 消息泵与 CefApp 销毁必须在 Swing EDT 串行执行，避免与 doMessageLoopWork(0L) 竞态导致原生崩溃。
        if (SwingUtilities.isEventDispatchThread()) {
            shutdownAction.run()
        } else {
            runCatching { SwingUtilities.invokeAndWait(shutdownAction) }.onFailure {
                shutdownAction.run()
            }
        }
    }
}
