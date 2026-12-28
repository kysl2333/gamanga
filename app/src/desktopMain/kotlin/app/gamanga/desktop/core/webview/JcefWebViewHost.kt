package app.gamanga.desktop.core.webview

import app.gamanga.desktop.core.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.cef.CefApp
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.browser.OsrInputBridge
import org.cef.callback.CefBeforeDownloadCallback
import org.cef.callback.CefCookieVisitor
import org.cef.callback.CefDownloadItem
import org.cef.callback.CefDownloadItemCallback
import org.cef.handler.CefDisplayHandlerAdapter
import org.cef.handler.CefDownloadHandlerAdapter
import org.cef.handler.CefFocusHandlerAdapter
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.network.CefCookie
import org.cef.network.CefCookieManager
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** 内嵌浏览器的 UI 可观测状态。 */
data class BrowserUiState(
    val url: String = "about:blank",
    val title: String = "",
    val isLoading: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val mainFrameLoadError: String? = null,
    val mainFrameErrorUrl: String? = null,
    val loadErrorSeq: Long = 0L,
)

/**
 * JCEF 实现的半网页浏览器宿主（M2）。
 *
 * OSR 离屏渲染：CEF 的 paint 事件在 CEF 线程回调，转成 [java.awt.image.BufferedImage]
 * 后经 Compose 的 toPainter 绘制；鼠标/键盘事件由 Compose 层转发进来
 * （send* 是 protected，经 org.cef.browser.OsrInputBridge 同包桥接）。
 *
 * 三个 JCEF 152 OSR 的关键约束（都踩过坑）：
 *  1. **N_CreateBrowser 是异步的**：`createImmediately()` 只把创建任务投给 CEF UI
 *     线程，返回时原生 ref 仍未就绪；此窗口内调 loadURL / setFocus 会被
 *     JNI_GET_BROWSER_OR_RETURN 静默吞掉（no-op）。因此首屏 URL 必须走
 *     [client.createBrowser] 的 url 参数（跟随创建一起导航），焦点等操作挂
 *     onAfterCreated 回调，**不能**在 createImmediately 之后直调。
 *  2. **paint 帧的 GL 门槛**：`CefBrowserOsr.onPaint` 通知 listener 前要求内部
 *     GLCanvas 的 GLContext 可用，而 GLCanvas 默认不 realize——需 [GlCanvasHost]
 *     把它放进可见（屏幕外）的 Frame，否则 listener 收不到任何帧。
 *  3. **焦点必须显式给**：GLCanvas 住在不可聚焦的离屏 Frame 里，永远收不到 AWT
 *     focusGained，CefBrowserOsr 自带的 focusGained→setFocus 链路是死的；而
 *     Chromium 对无焦点的浏览器直接丢弃键盘事件（表现为「页面点得了但输不了
 *     文字」）。因此在 onAfterCreated 里 setFocus(true)，并由 UI 层在获得
 *     焦点/点击画布时经 [setFocus] 同步。
 *
 * Cookie 导出走 [CefCookieManager.visitUrlCookies]（比驱动 CDP 直接）；
 * 带 HttpOnly，正是原生 HTTP 层借会话需要的。
 *
 * @param initialUrl 首屏地址（随浏览器创建一起导航，避开创建竞态，见约束 1）
 */
/** 默认视口：和 [GlCanvasHost] 的初始尺寸一致，保证没人调 resize 时也有一帧能跑。 */
private const val DEFAULT_VIEWPORT_W = 1280
private const val DEFAULT_VIEWPORT_H = 720
private const val MAX_CEF_TITLE_CHARS = 8_192

/** 限制 CEF 标题回调长度，避免恶意或异常页面通过超大标题在状态流中分配大对象。 */
internal fun sanitizeCefTitle(title: String?): String {
    if (title.isNullOrEmpty()) return ""
    return if (title.length <= MAX_CEF_TITLE_CHARS) title else title.substring(0, MAX_CEF_TITLE_CHARS)
}

/**
 * 隐藏探针浏览器导航前 SSRF 快速拦截（不执行同步 DNS，零阻塞 CEF 线程）。
 *
 * CONSTRAINT: 阻断探针页经 3xx/JS 重定向至非 http(s) 协议或私网/环回/元数据字面量地址；
 * 域名级 DNS 校验仍由上层 [app.gamanga.desktop.plugin.PluginSandboxPolicy] 异步复核。
 */
internal fun isBlockedProbeNavigationUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty() || trimmed.equals("about:blank", ignoreCase = true)) return false
    return !app.gamanga.desktop.plugin.PluginSandboxPolicy.isSafeExternalUrlSyntax(
        rawUrl = trimmed,
        allowLoopbackForTest = false,
    )
}

/** 宿主异步创建与交接的显式所有权状态。 */
internal enum class HostLifecycleState {
    CREATING,
    CREATED,
    HANDED_OFF,
    CLOSED,
}

/**
 * 浏览器宿主的「已创建 / 已交接」显式所有权状态机。
 *
 * CONSTRAINT: 宿主构造在 IO 线程执行，完成切回调用方调度器交接前可能收到取消或异常；
 * 任何交接前的取消/失败路径都必须恰好关闭宿主一次，已交接后由接收方负责关闭且不得重复释放。
 */
internal class HostCreationHandoff<T : AutoCloseable> {
    private val lock = Any()
    private var state: HostLifecycleState = HostLifecycleState.CREATING
    private var resource: T? = null

    fun currentState(): HostLifecycleState = synchronized(lock) { state }

    /** 标记宿主已创建；若交接器已被关闭（例如取消已先发生），立即释放并返回 false。 */
    fun onCreated(value: T): Boolean {
        val shouldCloseImmediately = synchronized(lock) {
            if (state != HostLifecycleState.CREATING) {
                true
            } else {
                resource = value
                state = HostLifecycleState.CREATED
                false
            }
        }
        if (shouldCloseImmediately) {
            runCatching { value.close() }
            return false
        }
        return true
    }

    /** 原子将已创建宿主交接给调用方；若 publish 抛异常则立即回滚并关闭宿主一次。 */
    fun tryHandOff(publish: (T) -> Unit): Boolean {
        val target = synchronized(lock) {
            if (state != HostLifecycleState.CREATED) return false
            val res = resource ?: return false
            state = HostLifecycleState.HANDED_OFF
            resource = null
            res
        }
        try {
            publish(target)
            return true
        } catch (t: Throwable) {
            synchronized(lock) { state = HostLifecycleState.CLOSED }
            runCatching { target.close() }
            throw t
        }
    }

    /** 交接前发生取消或异常时关闭尚未交接的宿主（严格幂等，最多关闭一次）。 */
    fun closeIfNotHandedOff() {
        val toClose = synchronized(lock) {
            if (state == HostLifecycleState.HANDED_OFF || state == HostLifecycleState.CLOSED) {
                return
            }
            val res = resource
            resource = null
            state = HostLifecycleState.CLOSED
            res
        }
        if (toClose != null) {
            runCatching { toClose.close() }
        }
    }
}

/**
 * 在后台线程执行耗时宿主构造，并在切回调用方调度器后原子完成所有权交接；
 * 构造期或切线程窗口内发生取消/异常时保证已建宿主恰好释放一次。
 */
internal suspend fun <T : AutoCloseable> createAndHandOffHost(
    createDispatcher: CoroutineDispatcher = Dispatchers.IO,
    create: () -> T,
    handOff: (T) -> Unit,
): T {
    val handoff = HostCreationHandoff<T>()
    try {
        val created = withContext(createDispatcher) {
            currentCoroutineContext().ensureActive()
            val instance = create()
            if (!handoff.onCreated(instance)) {
                throw CancellationException("host creation cancelled before handoff")
            }
            currentCoroutineContext().ensureActive()
            instance
        }
        currentCoroutineContext().ensureActive()
        if (!handoff.tryHandOff(handOff)) {
            throw CancellationException("host handoff aborted")
        }
        return created
    } catch (t: Throwable) {
        handoff.closeIfNotHandedOff()
        throw t
    }
}

/**
 * @param forceFrames 主动泵帧（每 33ms 一次 `invalidate()`）。
 *   离屏（OSR）浏览器在**没有可见窗口**时，CEF 的 windowless 帧定时器可能根本不跑
 *   （实测 `windowlessFrameRate` 读出来是 0），于是合成器不产帧、`requestAnimationFrame`
 *   永远不触发 —— 依赖客户端渲染的站点（章节页服务端只给转圈占位）就永远没有图。
 *   隐藏探针（BrowserProbe）必须开；有界面的覆盖层靠真实交互产帧，不必开（省 CPU）。
 */
class JcefWebViewHost(
    initialUrl: String = "about:blank",
    private val forceFrames: Boolean = false,
    /** 启动前导入的 cookie（appPrefs 里存的上次登录态）。见 [importCookies]。 */
    initialCookies: Map<String, String> = emptyMap(),
    /** OSR 帧消费模式：可见覆盖层做合并光栅化，隐藏探针跳过整帧像素拷贝。 */
    private val renderMode: OsrRenderMode = OsrRenderMode.VISIBLE,
) : WebViewHost, AutoCloseable {

    private val client: CefClient = CefApp.getInstance().createClient()

    /**
     * 主浏览器实例。**必须晚于 handler 注册**（见 init 注释）：
     * onAfterCreated 可能在 createImmediately 内同步到达，handler 后注册就永远收不到。
     */
    private var browser: CefBrowser

    /**
     * realize JCEF 的隐藏 GLCanvas（OSR paint 帧的前置条件，见 [GlCanvasHost]）。
     * 尺寸固定不再跟随视口——视口由 [resize] 经 `browser_rect_` 单独管理。
     */
    private val glCanvasLock = Any()
    @Volatile
    private var glCanvas: GlCanvasHost? = null

    // CONSTRAINT: 必须声明在 init 块之前，否则 init 内 forceFrames 触发 startFramePump() 时该锁尚未初始化会抛 NPE。
    private val framePumpLock = Any()

    @Volatile
    private var framePump: java.util.concurrent.ScheduledExecutorService? = null

    /** 宿主生命周期与异步关闭状态机：保证 client.dispose 永不早于 onBeforeClose。 */
    private val lifecycle = JcefHostLifecycle()
    private val hostRegistered = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var fallbackCloseFuture: java.util.concurrent.ScheduledFuture<*>? = null

    private val _frame = kotlinx.coroutines.flow.MutableStateFlow<androidx.compose.ui.graphics.ImageBitmap?>(null)
    val frameFlow: kotlinx.coroutines.flow.StateFlow<androidx.compose.ui.graphics.ImageBitmap?> = _frame

    private val _frameMetrics = kotlinx.coroutines.flow.MutableStateFlow(OsrFrameMetrics())
    val frameMetrics: kotlinx.coroutines.flow.StateFlow<OsrFrameMetrics> = _frameMetrics

    private val paintWorker: java.util.concurrent.ExecutorService? = if (renderMode == OsrRenderMode.VISIBLE) {
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "osr-frame-convert").apply { isDaemon = true }
        }
    } else {
        null
    }

    private val paintDispatcher = OsrPaintDispatcher(
        mode = renderMode,
        onFramePublished = { bmp -> _frame.value = bmp },
        onMetricsUpdated = { metrics -> _frameMetrics.value = metrics },
        scheduleConvert = { task ->
            val exec = paintWorker
            if (exec != null && !exec.isShutdown) {
                runCatching { exec.execute(task) }
            }
        },
        minFrameIntervalMs = if (renderMode == OsrRenderMode.VISIBLE) VISIBLE_MIN_FRAME_INTERVAL_MS else 0L,
    )

    private val _uiState = kotlinx.coroutines.flow.MutableStateFlow(BrowserUiState())
    val uiState: kotlinx.coroutines.flow.StateFlow<BrowserUiState> = _uiState

    private val _interceptedDownload = kotlinx.coroutines.flow.MutableStateFlow<Pair<String, String>?>(null)
    val interceptedDownload: kotlinx.coroutines.flow.StateFlow<Pair<String, String>?> = _interceptedDownload

    fun dismissInterceptedDownload() {
        _interceptedDownload.value = null
    }

    /** 创建完成前收到的导航请求，挂到 onAfterCreated 后补发。 */
    @Volatile
    private var pendingUrl: String? = null

    /** CEF 侧焦点状态（onGotFocus/onTakeFocus 与 [setFocus] 共用的重入保护标志）。 */
    private val cefFocus = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 宿主窗口焦点状态（初始化前设默认 true，供 onAfterCreated 与 [setWindowFocused] 共用）。 */
    @Volatile
    private var windowFocused: Boolean = true

    /** 目标视口尺寸。创建完成前调用 resize 时先存着，onAfterCreated 后补应用。 */
    @Volatile
    private var viewport: Pair<Int, Int>? = null

    /** 视口重发用的单线程调度器（只在 resize 后短暂工作，daemon 不阻退出）。 */
    private val resizeRetry = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "osr-viewport").apply { isDaemon = true }
    }

    /**
     * 顺序关键：**先注册 handler，再创建浏览器**。
     * createImmediately() 里 onAfterCreated 可能同步到达，handler 晚注册就永远收不到
     * （踩过：浏览器其实创建成功、title 已变成 about:blank，但 created 标志永远为 false）。
     */
    init {
        client.addLoadHandler(object : CefLoadHandlerAdapter() {
            override fun onLoadingStateChange(
                b: CefBrowser?, isLoading: Boolean, canGoBack: Boolean, canGoForward: Boolean
            ) {
                if (lifecycle.isClosed) return
                _uiState.update {
                    it.copy(isLoading = isLoading, canGoBack = canGoBack, canGoForward = canGoForward)
                }
                // 主框架「加载完」是注入的最佳时机之一——**不能只等 onLoadEnd**：
                // 部分详情页有长期未完成的统计/广告请求，onLoadEnd 迟迟不触发，
                // 于是 target=_blank 的改写没执行、按钮点不动（实测                // 「各话按钮还是点不动，进度条一直在跑」）。
                if (!isLoading) injectNoBlank(b)
            }

            /** 文档开始加载就注入一次：此时 DOM 还没解析完，但 MutationObserver 会接住后续节点。 */
            override fun onLoadStart(
                b: CefBrowser?,
                frame: org.cef.browser.CefFrame?,
                transitionType: org.cef.network.CefRequest.TransitionType?
            ) {
                if (lifecycle.isClosed || frame == null || !frame.isMain) return
                val startUrl = runCatching { frame.getURL() }.getOrNull().orEmpty()
                // CONSTRAINT: CEF emits onLoadStart for chrome-error:// right after onLoadError;
                // only clear the recorded load error when a real http(s) navigation starts.
                if (startUrl.startsWith("http://", ignoreCase = true) ||
                    startUrl.startsWith("https://", ignoreCase = true)
                ) {
                    _uiState.update { it.copy(mainFrameLoadError = null, mainFrameErrorUrl = null) }
                }
                injectNoBlank(b)
            }

            override fun onLoadError(
                b: CefBrowser?,
                frame: org.cef.browser.CefFrame?,
                errorCode: org.cef.handler.CefLoadHandler.ErrorCode?,
                errorText: String?,
                failedUrl: String?,
            ) {
                if (lifecycle.isClosed || frame == null || !frame.isMain) return
                if (errorCode == null || errorCode == org.cef.handler.CefLoadHandler.ErrorCode.ERR_ABORTED) return
                if (failedUrl.isNullOrBlank() || failedUrl.equals("about:blank", ignoreCase = true)) return
                val summary = buildString {
                    append(errorCode.name)
                    val t = errorText?.trim().orEmpty()
                    if (t.isNotEmpty()) append(": ").append(t.take(120))
                }
                _uiState.update {
                    it.copy(
                        mainFrameLoadError = summary,
                        mainFrameErrorUrl = failedUrl,
                        loadErrorSeq = it.loadErrorSeq + 1L,
                    )
                }
            }

            /**
             * 页面加载完成后把 `target="_blank"` 全部改成 `_self`。
             *
             * **为什么不能只靠 onBeforePopup**（部分站点详情页实测
             * 「每话按钮点了没一点反应」）：`target="_blank"` 走的是「新建弹窗浏览器」
             * 流程，OSR 下弹窗不可见；即便在 onBeforePopup 里返回 true 并调 loadURL，
             * 这次导航也常常发生在弹窗创建上下文里被 CEF 丢弃（表现为彻底无反应）。
             * 直接把页面的 target 改掉，点击就变成普通同页导航，不经过弹窗路径。
             *
             * 站点章节列表是异步插入的，所以挂 MutationObserver 而不是只跑一次。
             */
            override fun onLoadEnd(b: CefBrowser?, frame: org.cef.browser.CefFrame?, httpStatusCode: Int) {
                if (lifecycle.isClosed || frame == null || !frame.isMain) return
                injectNoBlank(b)
            }
        })
        client.addDisplayHandler(object : CefDisplayHandlerAdapter() {
            override fun onAddressChange(b: CefBrowser?, frame: org.cef.browser.CefFrame?, url: String?) {
                if (lifecycle.isClosed) return
                if (frame != null && !frame.isMain) return
                _uiState.update { it.copy(url = url ?: "") }
            }

            override fun onTitleChange(b: CefBrowser?, title: String?) {
                if (lifecycle.isClosed) return
                _uiState.update { it.copy(title = sanitizeCefTitle(title)) }
            }
        })
        // 页面（自动聚焦的输入框等）请求焦点时回灌 setFocus。
        // **必须有重入保护**：setFocus(true) 会再触发 onGotFocus，无保护即 native↔Java
        // 无限递归，CEF UI 线程被占死。官方 OSR 样例同款 browserFocus_ 守卫。
        client.addFocusHandler(object : CefFocusHandlerAdapter() {
            override fun onGotFocus(b: CefBrowser?) {
                if (lifecycle.isClosed) return
                if (cefFocus.getAndSet(true)) return
                b?.setFocus(true)
            }

            override fun onTakeFocus(b: CefBrowser?, next: Boolean) {
                cefFocus.set(false) // 只记状态；此处再调 setFocus 同样会递归
            }
        })
        // 广告/劫持域名拦截（见 [AdBlocker]）：
        //  - onBeforeBrowse 拦顶层导航，避免页面被脚本带去 tsyndicate.com 变成错误页；
        //  - getResourceRequestHandler 拦子资源，省流量并避免广告脚本改坏 DOM
        //    （隐藏浏览器跑站点解码器时，DOM 被改坏就取不到章节图）。
        // 广告拦截与下载资源前置拦截：isDownload 在资源进入原生下载器前即阻断，双重避免 libcef.dll 崩溃。
        val adblockEnabled = System.getProperty("gamanga.adblock") != "0"
        client.addRequestHandler(object : org.cef.handler.CefRequestHandlerAdapter() {
            override fun onBeforeBrowse(
                b: CefBrowser?, frame: org.cef.browser.CefFrame?,
                request: org.cef.network.CefRequest?, userGesture: Boolean, isRedirect: Boolean
            ): Boolean {
                val url = request?.getURL().orEmpty()
                if (renderMode != OsrRenderMode.VISIBLE && isBlockedProbeNavigationUrl(url)) {
                    AppLog.w("Browser", "probe SSRF blocked navigation url=${sanitizeUrlForLog(url)}")
                    return true
                }
                if (adblockEnabled && AdBlocker.isBlocked(url)) {
                    AppLog.i("Browser", "adblock blocked navigation url=${sanitizeUrlForLog(url)}")
                    return true // 取消
                }
                return false
            }

            override fun getResourceRequestHandler(
                b: CefBrowser?, frame: org.cef.browser.CefFrame?,
                request: org.cef.network.CefRequest?, isNavigation: Boolean, isDownload: Boolean,
                requestInitiator: String?, disableJavascriptAccess: org.cef.misc.BoolRef?
            ): org.cef.handler.CefResourceRequestHandler? {
                val url = request?.getURL().orEmpty()
                if (isDownload) {
                    val fileName = url.substringAfterLast('/').substringBefore('?').substringBefore('#')
                    AppLog.w("Browser", "blocked resource download url=${sanitizeUrlForLog(url)} name=$fileName", null)
                    if (url.startsWith("http://", ignoreCase = true) ||
                        url.startsWith("https://", ignoreCase = true)
                    ) {
                        _interceptedDownload.value = url to fileName
                    }
                    return object : org.cef.handler.CefResourceRequestHandlerAdapter() {
                        override fun onBeforeResourceLoad(
                            b: CefBrowser?, frame: org.cef.browser.CefFrame?, request: org.cef.network.CefRequest?
                        ) = true
                    }
                }
                if (renderMode != OsrRenderMode.VISIBLE) {
                    if (isBlockedProbeNavigationUrl(url)) {
                        AppLog.w("Browser", "probe SSRF blocked resource url=${sanitizeUrlForLog(url)}")
                        return object : org.cef.handler.CefResourceRequestHandlerAdapter() {
                            override fun onBeforeResourceLoad(
                                b: CefBrowser?, frame: org.cef.browser.CefFrame?, request: org.cef.network.CefRequest?
                            ) = true
                        }
                    }
                    if (adblockEnabled && AdBlocker.isBlocked(url)) {
                        return object : org.cef.handler.CefResourceRequestHandlerAdapter() {
                            override fun onBeforeResourceLoad(
                                b: CefBrowser?, frame: org.cef.browser.CefFrame?, request: org.cef.network.CefRequest?
                            ) = true
                        }
                    }
                    // CONSTRAINT: Re-check every redirect hop on non-VISIBLE probe subresources before CEF follows it.
                    return object : org.cef.handler.CefResourceRequestHandlerAdapter() {
                        override fun onBeforeResourceLoad(
                            b: CefBrowser?, frame: org.cef.browser.CefFrame?, request: org.cef.network.CefRequest?
                        ): Boolean {
                            val hopUrl = request?.getURL().orEmpty()
                            if (isBlockedProbeNavigationUrl(hopUrl)) {
                                AppLog.w("Browser", "probe SSRF blocked redirect resource url=${sanitizeUrlForLog(hopUrl)}")
                                return true
                            }
                            return adblockEnabled && AdBlocker.isBlocked(hopUrl)
                        }
                    }
                }
                if (!adblockEnabled || !AdBlocker.isBlocked(url)) return null
                return object : org.cef.handler.CefResourceRequestHandlerAdapter() {
                    override fun onBeforeResourceLoad(
                        b: CefBrowser?, frame: org.cef.browser.CefFrame?, request: org.cef.network.CefRequest?
                    ) = true // 取消该请求
                }
            }
        })

        // 原生浏览器创建完成的唯一可靠信号：此刻起 setFocus / loadURL 才真正生效
        client.addLifeSpanHandler(object : CefLifeSpanHandlerAdapter() {
            override fun onBeforePopup(
                browser: CefBrowser?,
                frame: org.cef.browser.CefFrame?,
                targetUrl: String?,
                targetFrameName: String?
            ): Boolean {
                // target=_blank / window.open：改为当前窗口导航并取消弹窗。
                // **必须推迟到下一个事件循环**：在 onBeforePopup 回调里同步 loadURL
                // 会被 CEF 的弹窗创建流程吞掉（实测「点了没反应」的
                // 另一半原因）。页面级还有 NO_BLANK_TARGET_JS 兜底，这里是 JS 没
                // 生效时（脚本禁用的页 / window.open）的第二条腿。
                if (!targetUrl.isNullOrBlank()) {
                    val url = targetUrl
                    java.awt.EventQueue.invokeLater {
                        if (lifecycle.isClosed) return@invokeLater
                        runCatching {
                            if (lifecycle.isCreated) browser?.loadURL(url) else pendingUrl = url
                        }
                    }
                }
                return true
            }

            override fun onAfterCreated(b: CefBrowser?) {
                if (b == null) return
                when (lifecycle.onAfterCreated()) {
                    JcefHostLifecycle.CreatedAction.IGNORE -> return
                    JcefHostLifecycle.CreatedAction.CLOSE_BROWSER_NOW -> {
                        // CONSTRAINT: 推迟到下一轮 EDT 补发 close(true)，避免在原生 OnAfterCreated 栈帧内重入销毁。
                        postToEdt { runCatching { b.close(true) } }
                        return
                    }
                    JcefHostLifecycle.CreatedAction.INITIALIZE -> Unit
                }
                // 用回调里的实例而非 browser 属性：同步回调时属性可能尚未赋值
                cefFocus.set(true)
                b.setFocus(true)
                runCatching { b.setWindowlessFrameRate(if (renderMode == OsrRenderMode.VISIBLE) 60 else 30) }
                pendingUrl?.let { url ->
                    pendingUrl = null
                    b.loadURL(url)
                }
                // **必须给一个非零视口**（真正原因）：
                // 窗口化/离屏浏览器在没收到 wasResized 之前 `browser_rect_` 是 0×0，
                // 合成器没有表面 → 一帧都不产出 → **requestAnimationFrame 永远不触发**。
                // 页面照样能加载（网络/解析不需要布局），但所有"客户端异步渲染"的站点
                // （比如章节页服务端只给转圈占位，图片靠 JS 动态插入）就永远出不来图，
                // 表现为「该话没有图片」，而且 document.visibilityState 还是 visible，极难怀疑。
                // 隐藏探针（BrowserProbe）从不调 resize，所以之前必定踩这个坑。
                val (vw, vh) = viewport ?: (DEFAULT_VIEWPORT_W to DEFAULT_VIEWPORT_H)
                applyViewport(b, vw, vh)
            }

            override fun onBeforeClose(b: CefBrowser?) {
                if (lifecycle.onBeforeClose() == JcefHostLifecycle.BeforeCloseAction.DISPOSE_CLIENT_AND_CANVAS) {
                    cancelFallbackCloseTimer()
                    // CONSTRAINT: 必须通过 invokeLater 推迟到原生 OnBeforeClose 栈帧返回后再 dispose client，
                    // 避免在 N_DoMessageLoopWork 回调链内销毁自身引发 libcef.dll 原生崩溃。
                    postToEdt { disposeClientAndCanvasOnEdt() }
                }
            }
        })

        // 拦截网页内的文件/APK 下载，防止离屏 CEF 因无弹窗路径或下载回调异常崩溃。
        client.addDownloadHandler(object : CefDownloadHandlerAdapter() {
            override fun onBeforeDownload(
                browser: CefBrowser?,
                downloadItem: CefDownloadItem?,
                suggestedName: String?,
                callback: CefBeforeDownloadCallback?,
            ): Boolean {
                val dlUrl = downloadItem?.getURL().orEmpty()
                val name = suggestedName.orEmpty().ifBlank { downloadItem?.getSuggestedFileName().orEmpty() }
                AppLog.w("Browser", "intercepted download url=${sanitizeUrlForLog(dlUrl)} name=$name", null)
                if (dlUrl.startsWith("http://", ignoreCase = true) ||
                    dlUrl.startsWith("https://", ignoreCase = true)
                ) {
                    _interceptedDownload.value = dlUrl to name
                }
                return true
            }

            override fun onDownloadUpdated(
                browser: CefBrowser?,
                downloadItem: CefDownloadItem?,
                callback: CefDownloadItemCallback?,
            ) {
                runCatching { callback?.cancel() }
            }
        })

        // 先灌 cookie 再导航首屏：异步探测已有 cookie 仅补缺失项，避免在构造期同步阻塞等待。
        val deferInitialNavigation = initialCookies.isNotEmpty()
        browser = client.createBrowser(if (deferInitialNavigation) "about:blank" else initialUrl, true, false)
        browser.createImmediately()
        if (deferInitialNavigation) {
            importCookiesAsync(initialUrl, initialCookies) {
                open(initialUrl)
            }
        }
        if (hostRegistered.compareAndSet(false, true)) {
            CefRuntime.onHostCreated(visible = renderMode == OsrRenderMode.VISIBLE)
        }
        browser.renderHandler.setOnPaintListener { event ->
            paintDispatcher.onPaint(event.popup, event.renderedFrame, event.width, event.height)
        }
        // 帧率必须显式给：CEF 的 windowless 帧定时器是 rAF 的唯一驱动；
        // 可见模式默认 40fps 并随窗口失焦动态降至 15fps，在保证滚动顺滑的同时大幅降低 OSR 全帧纹理上传与核显占用。
        val initialFps = when {
            renderMode != OsrRenderMode.VISIBLE -> HIDDEN_PROBE_FPS
            windowFocused -> VISIBLE_FOCUSED_FPS
            else -> VISIBLE_UNFOCUSED_FPS
        }
        runCatching { browser.setWindowlessFrameRate(initialFps) }
        if (forceFrames) startFramePump()
        // CONSTRAINT: 仅将必须触碰 Swing JFrame 的 GlCanvasHost 挂载投递到 EDT，
        // 避免隐藏探针或可见层在同步 JNI 构造期阻塞桌面 EDT；并检查 closed 防止取消后泄漏离屏窗口。
        browser.uiComponent?.let { component ->
            val attachCanvas = Runnable {
                if (lifecycle.isClosed) return@Runnable
                val canvasHost = runCatching {
                    GlCanvasHost(component, DEFAULT_VIEWPORT_W, DEFAULT_VIEWPORT_H)
                }.getOrNull() ?: return@Runnable
                var disposeImmediately = false
                synchronized(glCanvasLock) {
                    if (lifecycle.isClosed) {
                        disposeImmediately = true
                    } else {
                        glCanvas = canvasHost
                    }
                }
                if (disposeImmediately) {
                    runCatching { canvasHost.dispose() }
                }
            }
            if (javax.swing.SwingUtilities.isEventDispatchThread()) {
                attachCanvas.run()
            } else {
                javax.swing.SwingUtilities.invokeLater(attachCanvas)
            }
        }
    }

    fun frame(): androidx.compose.ui.graphics.ImageBitmap? = _frame.value

    /**
     * 导航到 [url]。创建未完成时先挂起，onAfterCreated 后补发
     * （N_CreateBrowser 异步，此刻 loadURL 是静默 no-op，见类注释约束 1）。
     */
    override fun open(url: String) {
        if (lifecycle.isClosed) return
        if (lifecycle.isCreated) browser.loadURL(url) else pendingUrl = url
    }

    fun goBack() {
        if (!lifecycle.isClosed) browser.goBack()
    }

    fun goForward() {
        if (!lifecycle.isClosed) browser.goForward()
    }

    fun reload() {
        if (!lifecycle.isClosed) browser.reload()
    }

    /**
     * 同步 OSR 视口尺寸（Compose 画布像素；CEF 按设备像素渲染，hidpi 下天然清晰）。
     *
     * 视口**只有一个写者**：[OsrInputBridge.setViewRect] 直写 `browser_rect_` 并
     * wasResized + invalidate。刻意不再让 [GlCanvasHost] 跟着改尺寸——两个写者会互相
     * 覆盖，且 canvas 每次 resize 都要在 EDT 上抢 GLContext，而 CEF 线程的 paint 也
     * 在抢，抢输的帧被 `CefBrowserOsr.onPaint` 静默丢弃（详见 [GlCanvasHost] 注释）。
     */
    /**
     * 每 33ms 逼一帧。`invalidate()` 会让 CEF 重新合成 → 帧定时器被重新唤醒 →
     * rAF 恢复回调。代价是隐藏探针持续占一点 CPU，但取图只在需要时跑，可接受。
     */
    private fun startFramePump() {
        synchronized(framePumpLock) {
            if (lifecycle.isClosed || framePump != null) return
            val exec = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "cef-frame-pump").apply { isDaemon = true }
            }
            framePump = exec
            exec.scheduleWithFixedDelay({
                runCatching { forceRepaint() }
            }, 0, 33, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    /**
     * 暂停帧泵。
     *
     * 隐藏浏览器会话复用（45 秒）后，帧泵仍在每 33ms 泵一次——
     * 空闲期白白占 CPU，机器慢的时候能感觉到整体响应变钝。复用回收时调这个。
     */
    fun pauseFramePump() {
        val exec = synchronized(framePumpLock) {
            val prev = framePump
            framePump = null
            prev
        }
        runCatching { exec?.shutdownNow() }
    }

    /** 恢复帧泵（下次复用前调；[forceFrames] 为 false 的 host 不受影响）。 */
    fun resumeFramePump() {
        if (forceFrames && !lifecycle.isClosed) startFramePump()
    }

    /**
     * `CefBrowser_N.invalidate()` 是 protected，只能反射调（和 [applyViewport] 同一个套路）。
     *
     * **Method 缓存一次**：旧实现每 33ms 都 `getDeclaredMethod` + `setAccessible`，
     * 30 次/秒的反射查找纯属浪费（每秒几十微秒 × 常驻 host）。
     */
    private fun forceRepaint() {
        if (lifecycle.isClosed || !lifecycle.isCreated) return
        OsrInputBridge.invalidate(browser)
    }

    fun resize(width: Int, height: Int) {
        if (lifecycle.isClosed || width <= 0 || height <= 0) return
        viewport = width to height
        if (lifecycle.isCreated) applyViewport(browser, width, height)
    }

    /**
     * 下发视口并确保真的画出新尺寸的帧。
     *
     * 一次 wasResized 不保证有帧回来（paint 仍可能与 EDT 上 CEF 自己的
     * `invokeLater(repaint)` 抢 GLContext 而丢掉一帧），所以帧尺寸没对上就在
     * 100ms 后补一次 invalidate，最多 [RETRY_TIMES] 次。只在 resize 后短暂运行，
     * 不是常驻轮询。
     */
    private fun applyViewport(b: CefBrowser, w: Int, h: Int, attempt: Int = 0) {
        if (lifecycle.isClosed) return
        if (!OsrInputBridge.setViewRect(b, w, h)) {
            glCanvas?.resize(w, h) // 反射失效的退路
            return
        }
        if (attempt >= RETRY_TIMES || resizeRetry.isShutdown) return
        resizeRetry.schedule({
            if (lifecycle.isClosed || viewport != (w to h)) return@schedule // 拖拽连发或已关闭时丢弃过期目标
            val m = _frameMetrics.value
            if (m.frameCount == 0L || abs(m.width - w) > 2 || abs(m.height - h) > 2) {
                applyViewport(b, w, h, attempt + 1)
            }
        }, RETRY_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    fun currentUrl(): String = if (lifecycle.isClosed) "" else browser.getURL() ?: ""

    /**
     * 注入「把所有 `a[target=_blank]` 改成 `_self`」的脚本（可重复调用）。
     *
     * 注入点有三处（onLoadStart / onLoadEnd / loading 变 false），脚本本身幂等：
     * `fix()` 每次都跑，MutationObserver 只装一次。
     */
    private fun injectNoBlank(b: CefBrowser?) {
        if (lifecycle.isClosed) return
        runCatching { b?.executeJavaScript(NO_BLANK_TARGET_JS, "", 0) }
    }

    /**
     * 同步 CEF 焦点。UI 层在 OSR 画布获得焦点/被点击时调 true，失去焦点调 false；
     * 不调用时 Chromium 丢弃键盘事件（OSR 无自然焦点来源，见类注释第 3 条）。
     */
    fun setFocus(focused: Boolean) {
        if (lifecycle.isClosed || !lifecycle.isCreated) return
        cefFocus.set(focused)
        browser.setFocus(focused)
    }

    /** 随宿主窗口焦点状态动态调节 OSR 帧率与纹理上传节拍（前台 40fps / 失焦 15fps）。 */
    fun setWindowFocused(focused: Boolean) {
        if (lifecycle.isClosed || renderMode != OsrRenderMode.VISIBLE) return
        windowFocused = focused
        paintDispatcher.setMinFrameIntervalMs(
            if (focused) VISIBLE_MIN_FRAME_INTERVAL_MS else VISIBLE_UNFOCUSED_MIN_FRAME_INTERVAL_MS,
        )
        if (lifecycle.isCreated) {
            runCatching {
                browser.setWindowlessFrameRate(if (focused) VISIBLE_FOCUSED_FPS else VISIBLE_UNFOCUSED_FPS)
            }
        }
    }

    /**
     * 导出 [domain] 下全部 cookie（含 HttpOnly）。无 cookie 时最多阻塞 3 秒返回空表。
     */
    override fun exportCookies(domain: String, timeoutMs: Long): Map<String, String> {
        val collector = CookieCollectState()
        val visitor = CefCookieVisitor { cookie, count, total, _ ->
            collector.onVisit(cookie.name, cookie.value, count, total)
        }
        val started = CefCookieManager.getGlobalManager()
            .visitUrlCookies("https://$domain", true, visitor)
        if (!started) return emptyMap()
        val snapshot = collector.awaitSnapshot(timeoutMs)
        // 读完之后立刻落盘：不 flush 的话新登录的 cookie 只在内存，应用被直接杀掉就丢。
        runCatching { CefCookieManager.getGlobalManager().flushStore { } }
        return snapshot
    }

    /**
     * 把上次保存的 cookie 写进 CEF 的 cookie store（建浏览器前调用）。
     *
     * appPrefs 里的登录态原先只喂给原生 HTTP 适配器（[app.gamanga.desktop.source.Sources]
     * 的 cookie provider），内嵌浏览器自己永远是空会话——这就是"每次都要重新登录"的
     * 另一半原因（另一半是 CefSettings 没配 cache_path，见 CefRuntime）。
     * 过期时间给到一年：session cookie 由 persist_session_cookies 管，这两种都盖上。
     */
    /**
     * 异步将上次保存的 cookie 补充写入 CEF cookie store（仅补缺失项，绝不覆盖已有新会话），
     * 完成后触发 [onReady] 导航首屏，避免构造阶段同步阻塞等待。
     */
    private fun importCookiesAsync(url: String, cookies: Map<String, String>, onReady: () -> Unit) {
        val domain = runCatching { java.net.URI(url).host }.getOrNull()
        if (domain.isNullOrBlank()) {
            onReady()
            return
        }
        val manager = CefCookieManager.getGlobalManager()
        val existing = java.util.Collections.synchronizedSet(HashSet<String>())
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        val finish: () -> Unit = {
            if (completed.compareAndSet(false, true) && !lifecycle.isClosed) {
                val now = java.util.Date()
                val expires = java.util.Date(now.time + 365L * 24 * 60 * 60 * 1000)
                var wroteAny = false
                cookies.forEach { (name, value) ->
                    if (name in existing) return@forEach
                    runCatching {
                        manager.setCookie(
                            "https://$domain",
                            CefCookie(name, value, domain, "/", false, false, now, now, true, expires)
                        )
                        wroteAny = true
                    }
                }
                if (wroteAny) {
                    runCatching { manager.flushStore { } }
                }
                onReady()
            }
        }
        val visitor = CefCookieVisitor { cookie, _, _, _ ->
            existing.add(cookie.name)
            true
        }
        val started = runCatching { manager.visitUrlCookies("https://$domain", true, visitor) }.getOrDefault(false)
        if (!started) {
            finish()
            return
        }
        val flushed = runCatching { manager.flushStore { finish() } }.getOrDefault(false)
        if (!flushed) {
            finish()
            return
        }
        fallbackCloseExecutor.schedule({ finish() }, 150L, TimeUnit.MILLISECONDS)
    }

    override fun close() {
        if (hostRegistered.compareAndSet(true, false)) {
            CefRuntime.onHostClosed(visible = renderMode == OsrRenderMode.VISIBLE)
        }
        val action = lifecycle.requestClose()
        if (action == JcefHostLifecycle.CloseAction.NO_OP) return
        paintDispatcher.close()
        runCatching { paintWorker?.shutdownNow() }
        resizeRetry.shutdownNow()
        pauseFramePump()

        // CONSTRAINT: browser.close(true) 与 client.dispose() 必须统一在 EDT 串行执行并与
        // CefApp.doMessageLoopWork 同线程；client.dispose() 仅在 onBeforeClose（或兜底超时）后执行。
        if (action == JcefHostLifecycle.CloseAction.CLOSE_BROWSER_AND_SCHEDULE_FALLBACK) {
            postToEdt { runCatching { browser.close(true) } }
        }
        scheduleFallbackCloseTimer()
    }

    private fun scheduleFallbackCloseTimer() {
        cancelFallbackCloseTimer()
        fallbackCloseFuture = fallbackCloseExecutor.schedule({
            when (lifecycle.onFallbackTimeout()) {
                JcefHostLifecycle.TimeoutAction.NO_OP -> Unit
                JcefHostLifecycle.TimeoutAction.CLOSE_BROWSER_AND_DISPOSE -> {
                    postToEdt {
                        runCatching { browser.close(true) }
                        postToEdt { disposeClientAndCanvasOnEdt() }
                    }
                }
                JcefHostLifecycle.TimeoutAction.DISPOSE_ONLY -> {
                    postToEdt { disposeClientAndCanvasOnEdt() }
                }
            }
        }, CLOSE_FALLBACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun cancelFallbackCloseTimer() {
        fallbackCloseFuture?.cancel(false)
        fallbackCloseFuture = null
    }

    private fun disposeClientAndCanvasOnEdt() {
        if (hostRegistered.compareAndSet(true, false)) {
            CefRuntime.onHostClosed(visible = renderMode == OsrRenderMode.VISIBLE)
        }
        runCatching { client.dispose() }
        val canvas = synchronized(glCanvasLock) {
            val c = glCanvas
            glCanvas = null
            c
        }
        runCatching { canvas?.dispose() }
    }

    private fun postToEdt(block: () -> Unit) {
        javax.swing.SwingUtilities.invokeLater(block)
    }

    // ---- 输入转发 ----

    fun sendMouseEvent(e: MouseEvent) {
        if (!lifecycle.isClosed && lifecycle.isCreated) {
            OsrInputBridge.sendMouseEvent(browser, e)
            if (e.id != MouseEvent.MOUSE_MOVED) CefRuntime.pumpSoon()
        }
    }

    fun sendKeyEvent(e: KeyEvent) {
        if (!lifecycle.isClosed && lifecycle.isCreated) {
            OsrInputBridge.sendKeyEvent(browser, e)
            CefRuntime.pumpSoon()
        }
    }

    fun sendWheelEvent(e: MouseWheelEvent) {
        if (!lifecycle.isClosed && lifecycle.isCreated) {
            OsrInputBridge.sendMouseWheelEvent(browser, e)
            CefRuntime.pumpSoon()
        }
    }

    /**
     * 在页面里执行 JS（借浏览器上下文运行站点脚本）。
     * JCEF 的 executeJavaScript 不返回结果，取结果靠页面改 `document.title`
     * ——见 [app.gamanga.desktop.source.BrowserProbe]。
     */
    fun executeJavaScript(js: String) {
        if (!lifecycle.isClosed && lifecycle.isCreated) browser.executeJavaScript(js, "", 0)
    }

    internal companion object {
        private const val VISIBLE_FOCUSED_FPS = 40
        private const val VISIBLE_UNFOCUSED_FPS = 15
        private const val HIDDEN_PROBE_FPS = 20
        private const val VISIBLE_MIN_FRAME_INTERVAL_MS = 24L
        private const val VISIBLE_UNFOCUSED_MIN_FRAME_INTERVAL_MS = 67L
        /** 视口下发后等新帧的最长重试次数（10 × 100ms = 1s 内收敛）。 */
        const val RETRY_TIMES = 10
        const val RETRY_DELAY_MS = 100L
        /** 兜底释放超时：极端情况下 onBeforeClose 未到达时防止 CefClient / 离屏画布泄漏。 */
        const val CLOSE_FALLBACK_TIMEOUT_MS = 3_000L

        val fallbackCloseExecutor: java.util.concurrent.ScheduledExecutorService =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "cef-close-fallback").apply { isDaemon = true }
            }

        internal fun shutdownFallbackCloseExecutor() {
            runCatching { fallbackCloseExecutor.shutdownNow() }
        }

        /** 去除 URL 中的 query 与 fragment，避免日志泄露令牌或敏感参数。 */
        fun sanitizeUrlForLog(url: String): String = url.substringBefore('?').substringBefore('#')

        /**
         * 把页面里所有 `target="_blank"` 改成 `_self`，并持续观察新增节点。
         * 见 LoadHandler.onLoadEnd 的注释（部分站点每话按钮点不动的根因）。
         */
        val NO_BLANK_TARGET_JS = """
            (function(){
              function fix(){
                var as = document.querySelectorAll('a[target="_blank"]');
                for (var i = 0; i < as.length; i++) as[i].target = '_self';
              }
              try { fix(); } catch (e) {}
              if (window.__gaNoBlankObs) return;
              try {
                new MutationObserver(fix).observe(document.documentElement || document,
                  {childList: true, subtree: true});
                window.__gaNoBlankObs = true;
              } catch (e) {}
            })();
        """.trimIndent()
    }
}

/** 从全局 CEF Cookie Store 导出的结构化 Cookie（保留原始父域、路径与 HttpOnly/Secure 属性）。 */
data class ExportedCefCookie(
    val name: String,
    val value: String,
    val domain: String,
    val path: String = "/",
    val secure: Boolean? = null,
    val httpOnly: Boolean = false,
) {
    fun normalizedDomain(): String = domain.trim().lowercase().trimStart('.').trimEnd('.')
}

@Volatile
private var cachedObservedCefUa: String? = null

/** 合成当前已启动 JCEF Chromium 主版本对应的 Windows 桌面端 User-Agent（未启动返回 null，零冷启动）。 */
internal fun observedCefUserAgent(): String? {
    cachedObservedCefUa?.let { return it }
    if (!CefRuntime.isStarted) return null
    // CONSTRAINT: Windows desktop build synthesizes UA from Chromium's actual major version without cold-starting CEF.
    return runCatching {
        val major = CefApp.getInstance().version?.CHROME_VERSION_MAJOR ?: 0
        if (major > 0) {
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$major.0.0.0 Safari/537.36"
                .also { cachedObservedCefUa = it }
        } else {
            null
        }
    }.getOrNull()
}

/**
 * 只读、可取消地从全局 CEF Cookie Store 导出指定域名的结构化 Cookie。
 *
 * CONSTRAINT: 未启动 CEF 时绝不触发冷启动，直接返回空表；只读导出不触发冗余 `flushStore` 落盘。
 */
internal suspend fun exportCefCookiesDetailed(domain: String, timeoutMs: Long): List<ExportedCefCookie> {
    if (!CefRuntime.isStarted) return emptyList()
    val normHost = domain.trim().lowercase().trimStart('.').trimEnd('.')
    if (normHost.isEmpty() || normHost.any { it.isWhitespace() || it == '/' || it == '@' || it == ':' || it == '?' || it == '#' }) {
        return emptyList()
    }
    val collector = CookieCollectState()
    val visitor = CefCookieVisitor { cookie, count, total, _ ->
        collector.onVisitDetailed(
            cookie = ExportedCefCookie(
                name = cookie.name,
                value = cookie.value,
                domain = cookie.domain?.takeIf { it.isNotBlank() } ?: normHost,
                path = cookie.path?.takeIf { it.isNotBlank() } ?: "/",
                secure = cookie.secure,
                httpOnly = cookie.httponly,
            ),
            count = count,
            total = total,
        )
    }
    val started = try {
        withContext(Dispatchers.IO) {
            CefCookieManager.getGlobalManager().visitUrlCookies("https://$normHost", true, visitor)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        return emptyList()
    }
    if (!started) return emptyList()
    return collector.awaitDetailedSnapshotCancellable(timeoutMs)
}

/**
 * 只读、可取消地从全局 CEF Cookie Store 导出指定域名的 Cookie 键值表。
 *
 * CONSTRAINT: 未启动 CEF 时绝不触发冷启动，直接返回空表；只读导出不触发冗余 `flushStore` 落盘。
 */
internal suspend fun exportCefCookiesReadOnly(domain: String, timeoutMs: Long): Map<String, String> =
    exportCefCookiesDetailed(domain, timeoutMs).associate { it.name to it.value }

/**
 * 线程安全的 JCEF Cookie 收集器。
 *
 * CONSTRAINT: JCEF `CefCookieVisitor.visit` 的 `count` 为 0-based（0 .. total - 1），
 * 最后一条回调满足 `count + 1 >= total`，且 CEF IO 线程可能在超时或取消后继续回调，必须加锁并做快照隔离。
 */
internal class CookieCollectState {
    private val lock = Any()
    private val detailed = LinkedHashMap<Triple<String, String, String>, ExportedCefCookie>()
    private val latch = CountDownLatch(1)
    private val done = CompletableDeferred<Unit>()
    private var closed = false

    fun onVisitDetailed(cookie: ExportedCefCookie, count: Int, total: Int): Boolean {
        var shouldDone = false
        val normDomain = cookie.normalizedDomain()
        val normPath = cookie.path.ifBlank { "/" }
        synchronized(lock) {
            if (closed) return false
            detailed[Triple(normDomain, normPath, cookie.name)] = cookie.copy(
                domain = normDomain.ifEmpty { cookie.domain },
                path = normPath,
            )
            if (total <= 0 || count + 1 >= total) {
                shouldDone = true
            }
        }
        if (shouldDone) {
            latch.countDown()
            done.complete(Unit)
        }
        return true
    }

    fun onVisit(name: String, value: String, count: Int, total: Int): Boolean =
        onVisitDetailed(
            cookie = ExportedCefCookie(name = name, value = value, domain = ""),
            count = count,
            total = total,
        )

    fun awaitSnapshot(timeoutMs: Long): Map<String, String> {
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return closeAndDetailedSnapshot().associate { it.name to it.value }
    }

    suspend fun awaitDetailedSnapshotCancellable(timeoutMs: Long): List<ExportedCefCookie> {
        try {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                done.await()
            }
        } catch (t: Throwable) {
            synchronized(lock) {
                closed = true
            }
            throw t
        }
        return closeAndDetailedSnapshot()
    }

    suspend fun awaitSnapshotCancellable(timeoutMs: Long): Map<String, String> =
        awaitDetailedSnapshotCancellable(timeoutMs).associate { it.name to it.value }

    private fun closeAndDetailedSnapshot(): List<ExportedCefCookie> = synchronized(lock) {
        closed = true
        detailed.values.toList()
    }
}
