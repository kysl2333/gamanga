package app.gamanga.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.focusable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.resolveEventWindow
import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.core.webview.CefRuntime
import app.gamanga.desktop.core.webview.JcefWebViewHost
import app.gamanga.desktop.core.webview.createAndHandOffHost
import app.gamanga.desktop.model.ShortcutAction
import app.gamanga.desktop.model.ShortcutStore
import app.gamanga.desktop.ui.shell.LocalComposeWindow
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Canvas
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import kotlin.math.roundToInt

/**
 * 内嵌浏览器覆盖层（M2）。
 *
 * 顶栏：后退/前进/刷新 + 地址栏 + 导出 Cookie + 关闭；主体是 OSR 画面
 * （CEF paint 帧经 BufferedImagePainter 绘制），鼠标/键盘事件转发给 CEF。
 *
 * 首次启动会阻塞下载 CEF 原生库（~150MB），期间展示阶段进度。
 */
@Composable
fun EmbeddedBrowserOverlay(
    url: String,
    domain: String,
    onClose: () -> Unit,
    onCookiesExported: (Map<String, String>) -> Unit,
    /** 上次保存的登录态 cookie，建浏览器前灌进 CEF（见 [JcefWebViewHost.importCookies]）。 */
    initialCookies: Map<String, String> = emptyMap(),
    /** 可选：网页登录模式下的 Cookie 导出白名单域名（未指定时仅导出初始登录域名）。 */
    allowedLoginCookieHosts: Set<String> = emptySet(),
    /** 可选：网页登录模式下的状态轮询钩子，返回 true 时自动导出 Cookie 并完成登录。 */
    onCheckLoginStatus: (suspend (url: String, title: String) -> Boolean)? = null,
    /** 可选：网页登录完成回调（自动命中或点击「完成登录」触发），Cookie 按域名隔离分组。 */
    onLoginCompleted: (suspend (finalUrl: String, cookiesByHost: Map<String, Map<String, String>>) -> Unit)? = null,
) {
    var stage by remember { mutableStateOf("准备中") }
    var cefError by remember { mutableStateOf<String?>(null) }
    var ready by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        suspendRunCatching {
            withContext(Dispatchers.IO) { CefRuntime.ensureStarted { s -> stage = s } }
        }.onSuccess {
            ready = true
        }.onFailure { t ->
            AppLog.w("Browser", "CEF 引擎启动失败", t)
            cefError = t.message ?: t::class.simpleName
        }
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        when {
            cefError != null -> Column(
                Modifier.align(Alignment.Center).widthIn(max = 420.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("浏览器引擎启动失败", fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(8.dp))
                Text(cefError!!, fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
                Spacer(Modifier.height(12.dp))
                Text(
                    "请关闭 GA漫画 后重新打开。浏览器内核同一时间只允许一个进程使用，" +
                        "上一个窗口（或它没退干净的浏览器子进程）还在时会起不来。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(16.dp))
                OutlinedButton(
                    onClick = onClose,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Tokens.Color.TextPrimary),
                ) { Text("关闭（返回）") }
            }

            !ready -> Column(
                Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                LoadingArc(size = 32.dp)
                Spacer(Modifier.height(12.dp))
                Text(stage, fontSize = 14.sp)
                Spacer(Modifier.height(4.dp))
                val installedHint = remember { CefRuntime.isRuntimeInstalled() }
                Text(
                    if (installedHint) "正在准备并启动内置浏览器内核，请稍候…"
                    else "首次运行需下载浏览器内核（约 150MB，仅此一次）；之后由后台预热，秒开",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(16.dp))
                // CEF 起不来时原来只能干等（用户实测「卡在准备中、无法操作」）。
                // 给一个明确的退出口——至少能回到阅读器/书架。
                OutlinedButton(
                    onClick = onClose,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Tokens.Color.TextPrimary),
                ) { Text("取消（返回）") }
            }

            else -> BrowserContent(
                url = url,
                domain = domain,
                onClose = onClose,
                onCookiesExported = onCookiesExported,
                initialCookies = initialCookies,
                allowedLoginCookieHosts = allowedLoginCookieHosts,
                onCheckLoginStatus = onCheckLoginStatus,
                onLoginCompleted = onLoginCompleted,
            )
        }
    }
}

/**
 * 先建宿主、再渲染界面（修「点浏览器卡在准备中、整个窗口无法操作」）。
 *
 * [JcefWebViewHost] 的构造里有三个**同步 JNI** 调用：`CefApp.getInstance()`、
 * `createBrowser()`、`createImmediately()`。原来它写在 `remember { }` 里——也就是在
 * Compose 组合期、**EDT 上**执行。CEF 内部一旦等锁/等进程（比如上次的 CEF 子进程
 * 没退干净、user-data-dir 被占），EDT 就永久阻塞：界面停在「准备中」，连关闭按钮
 * 都点不动（用户实测「无法进行任何操作」）。
 *
 * 现在：构造放 IO 线程，UI 先渲染「正在创建浏览器」并保留关闭入口；
 * 超过 [HOST_BUILD_TIMEOUT_MS] 没建出来就显示失败原因 + 重试/关闭。
 */
@Composable
private fun BrowserContent(
    url: String,
    domain: String,
    onClose: () -> Unit,
    onCookiesExported: (Map<String, String>) -> Unit,
    initialCookies: Map<String, String> = emptyMap(),
    allowedLoginCookieHosts: Set<String> = emptySet(),
    onCheckLoginStatus: (suspend (url: String, title: String) -> Boolean)? = null,
    onLoginCompleted: (suspend (finalUrl: String, cookiesByHost: Map<String, Map<String, String>>) -> Unit)? = null,
) {
    var host by remember(url) { mutableStateOf<JcefWebViewHost?>(null) }
    var buildError by remember(url) { mutableStateOf<String?>(null) }
    var attempt by remember(url) { mutableIntStateOf(0) }

    // CONSTRAINT: 在宿主发布点绑定 DisposableEffect，避免交接完成后尚未进入 BrowserBody 即退出组合时漏关。
    DisposableEffect(host) {
        val owned = host
        onDispose { owned?.close() }
    }

    LaunchedEffect(url, attempt) {
        host = null
        buildError = null
        // CONSTRAINT: 通过显式「已创建 / 已交接」状态机在 IO 构造并原子交接回主线程；
        // 构造期或切回主线程窗口内发生取消或异常时，确保宿主恰好释放一次，不泄漏也不重复关闭。
        val built = suspendRunCatching {
            createAndHandOffHost(
                createDispatcher = Dispatchers.IO,
                create = { JcefWebViewHost(url, initialCookies = initialCookies) },
                handOff = { created -> host = created },
            )
        }
        built.onFailure {
            AppLog.w("Browser", "创建 WebView 失败 url=$url", it)
            buildError = it.message ?: it::class.simpleName ?: "未知错误"
        }
    }

    val ready = host
    when {
        buildError != null -> Column(
            Modifier.fillMaxSize().padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("浏览器创建失败", fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            Text(buildError!!, fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
            Spacer(Modifier.height(12.dp))
            Text(
                "先点「重试」。仍失败就关闭 GA漫画 后重新打开——" +
                    "浏览器内核同一时间只允许一个进程使用。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = { attempt += 1 },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Tokens.Color.Accent,
                        contentColor = Tokens.Color.OnAccent,
                    ),
                ) { Text("重试") }
                OutlinedButton(
                    onClick = onClose,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Tokens.Color.TextPrimary),
                ) { Text("关闭浏览器") }
            }
        }

        ready == null -> Column(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            LoadingArc(size = 32.dp)
            Spacer(Modifier.height(12.dp))
            Text("正在创建浏览器…", fontSize = 14.sp)
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = onClose,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Tokens.Color.TextPrimary),
            ) { Text("取消（返回）") }
        }

        else -> BrowserBody(
            host = ready,
            url = url,
            domain = domain,
            onClose = onClose,
            onCookiesExported = onCookiesExported,
            allowedLoginCookieHosts = allowedLoginCookieHosts,
            onCheckLoginStatus = onCheckLoginStatus,
            onLoginCompleted = onLoginCompleted,
        )
    }
}

@Composable
private fun BrowserBody(
    host: JcefWebViewHost,
    url: String,
    domain: String,
    onClose: () -> Unit,
    onCookiesExported: (Map<String, String>) -> Unit,
    allowedLoginCookieHosts: Set<String> = emptySet(),
    onCheckLoginStatus: (suspend (url: String, title: String) -> Boolean)? = null,
    onLoginCompleted: (suspend (finalUrl: String, cookiesByHost: Map<String, Map<String, String>>) -> Unit)? = null,
) {
    val uiState by host.uiState.collectAsState()
    val interceptedDownload by host.interceptedDownload.collectAsState()
    var address by remember { mutableStateOf(url) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val hostWindow = LocalComposeWindow.current

    /**
     * 键盘归属：true = 按键发给页面，false = 留给地址栏等 Compose 输入控件或失焦让路。
     */
    var pageHasKeys by remember { mutableStateOf(false) }
    var addressBarFocused by remember { mutableStateOf(false) }
    var imeFieldValue by remember { mutableStateOf(TextFieldValue("")) }
    var imePendingClearText by remember { mutableStateOf("") }
    val imeComposingFlag = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    var imeAnchorOffset by remember { mutableStateOf(IntOffset.Zero) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val imeDummy = remember { Canvas() }
    val textDeduplicator = remember(host) { BrowserImeDeduplicator() }
    /** 关闭流程只跑一次（防连点重复导出 cookie）。 */
    var closing by remember { mutableStateOf(false) }

    val keyRouter = remember(host, hostWindow) {
        BrowserKeyRouter(
            hostWindow = hostWindow,
            resolveWindow = { e -> resolveEventWindow(e) },
            isHostWindowActive = {
                hostWindow != null && hostWindow.isVisible && (hostWindow.isActive || hostWindow.isFocused)
            },
            isImeComposing = { imeComposingFlag.get() },
            onForwardKey = { e ->
                if (e.id != KeyEvent.KEY_TYPED ||
                    textDeduplicator.shouldForward(BrowserTextChannel.AWT_KEY_TYPED, e.keyChar)
                ) {
                    host.sendKeyEvent(e)
                }
            },
        )
    }

    DisposableEffect(host) {
        onDispose { host.close() }
    }
    LaunchedEffect(host) {
        // 等一帧：节点未完成布局时 requestFocus 会静默失败
        withFrameMillis { }
        runCatching { focusRequester.requestFocus() }
    }

    // 地址栏跟随真实导航：页面内点链接或跳转后保持与实际地址一致，只在未聚焦时同步以免覆盖用户输入。
    LaunchedEffect(uiState.url, addressBarFocused) {
        val u = uiState.url
        if (!addressBarFocused && u.isNotBlank() && u != "about:blank") address = u
    }

    var autoCompleting by remember { mutableStateOf(false) }

    fun isAllowedExportHost(candidateHost: String): Boolean {
        val target = candidateHost.trim().lowercase().trimEnd('.')
        if (target.isEmpty()) return false
        val anchors = if (allowedLoginCookieHosts.isNotEmpty()) {
            allowedLoginCookieHosts
        } else {
            setOf(domain.trim().lowercase().trimEnd('.'))
        }
        return anchors.any { anchor ->
            val a = anchor.trim().lowercase().trimStart('.').trimEnd('.')
            a.isNotEmpty() && (
                target == a ||
                    target.endsWith(".$a") ||
                    (a.endsWith(".$target") && '.' in target)
                )
        }
    }

    suspend fun exportLoginCookiesByHost(currentUrl: String): Map<String, Map<String, String>> =
        withContext(Dispatchers.IO) {
            val result = linkedMapOf<String, Map<String, String>>()
            val targetHosts = linkedSetOf<String>()
            val baseHost = domain.trim().lowercase().trimStart('.').trimEnd('.')
            if (baseHost.isNotEmpty() && isAllowedExportHost(baseHost)) {
                targetHosts += baseHost
            }
            allowedLoginCookieHosts.forEach { raw ->
                val h = raw.trim().lowercase().trimStart('.').trimEnd('.')
                if (h.isNotEmpty() && isAllowedExportHost(h)) {
                    targetHosts += h
                }
            }
            val landedUri = runCatching { java.net.URI(currentUrl) }.getOrNull()
            val landedScheme = landedUri?.scheme?.lowercase()
            val landedHost = landedUri?.host?.trim()?.lowercase()?.trimEnd('.')
            if ((landedScheme == "http" || landedScheme == "https") &&
                !landedHost.isNullOrEmpty() &&
                isAllowedExportHost(landedHost)
            ) {
                targetHosts += landedHost
            }
            for (h in targetHosts) {
                val detailed = runCatching {
                    app.gamanga.desktop.core.webview.exportCefCookiesDetailed(h, 1_500)
                }.getOrDefault(emptyList())
                val mapped = detailed.associate { it.name to it.value }
                if (mapped.isNotEmpty()) {
                    val keyUrl = if (h == landedHost) {
                        val port = if (landedUri.port > 0) ":${landedUri.port}" else ""
                        "$landedScheme://$h$port/"
                    } else {
                        "https://$h/"
                    }
                    result[keyUrl] = mapped
                }
            }
            result
        }

    suspend fun exportCurrentSessionForPluginSync(currentUrl: String, timeoutMs: Long): BrowserSessionSnapshot =
        withContext(Dispatchers.IO) {
            val hosts = linkedSetOf<String>()
            val initHost = domain.trim().lowercase().trimStart('.').trimEnd('.')
            if (initHost.isNotEmpty()) hosts += initHost
            val landedHost = runCatching { java.net.URI(currentUrl).host?.trim()?.lowercase()?.trimEnd('.') }
                .getOrNull()?.takeIf { it.isNotEmpty() }
            if (landedHost != null) hosts += landedHost
            val byUrl = linkedMapOf<String, List<app.gamanga.desktop.core.webview.ExportedCefCookie>>()
            for (h in hosts) {
                val list = runCatching {
                    app.gamanga.desktop.core.webview.exportCefCookiesDetailed(h, timeoutMs)
                }.getOrDefault(emptyList())
                if (list.isNotEmpty()) {
                    byUrl["https://$h/"] = list
                }
            }
            BrowserSessionSnapshot(
                landedUrl = currentUrl.takeIf { it.isNotBlank() && it != "about:blank" },
                cookiesByUrl = byUrl,
                userAgent = app.gamanga.desktop.core.webview.observedCefUserAgent(),
            )
        }

    suspend fun syncCurrentSessionToPlugins(currentUrl: String, timeoutMs: Long) {
        val snapshot = exportCurrentSessionForPluginSync(currentUrl, timeoutMs)
        if (snapshot.cookiesByUrl.isNotEmpty() || snapshot.landedUrl != null) {
            suspendRunCatching {
                app.gamanga.desktop.plugin.PluginManager.syncBrowserSessionForDomains(
                    initialDomain = domain,
                    landedUrl = snapshot.landedUrl,
                    cookiesByUrl = snapshot.cookiesByUrl,
                    userAgent = snapshot.userAgent,
                )
            }
        }
    }

    // 网页登录自动检测：LaunchedEffect 仅负责防抖与状态判定，命中后切至独立 scope 完成登录防页面 title/isLoading 变动误取消。
    LaunchedEffect(uiState.url, uiState.title, uiState.isLoading, onCheckLoginStatus, onLoginCompleted) {
        val checker = onCheckLoginStatus ?: return@LaunchedEffect
        val completer = onLoginCompleted ?: return@LaunchedEffect
        val curUrl = uiState.url
        if (closing || autoCompleting || curUrl.isBlank() || curUrl == "about:blank") return@LaunchedEffect
        kotlinx.coroutines.delay(350)
        val matched = try {
            checker(curUrl, uiState.title)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
        if (matched && !closing && !autoCompleting) {
            autoCompleting = true
            closing = true
            scope.launch {
                try {
                    val cookiesByHost = exportLoginCookiesByHost(curUrl)
                    completer(curUrl, cookiesByHost)
                    onClose()
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    snackbarHostState.showSnackbar("完成登录失败：${t.message ?: "未知错误"}")
                } finally {
                    closing = false
                    autoCompleting = false
                }
            }
        }
    }

    /**
     * 键盘转发走 AWT 的全局 [KeyEventDispatcher]，但严格按宿主窗口身份与真实画布焦点收口：
     * - 仅当事件属于当前宿主窗口且窗口处于可见激活态、画布持有焦点且地址栏未聚焦时才转发；
     * - 快捷键录制、老板键与输入法组合键（VK_PROCESSKEY）始终让路；
     * - 宿主窗口失焦、隐藏或覆盖层销毁时立即释放键盘归属。
     */
    DisposableEffect(host, hostWindow, keyRouter) {
        val kfm = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        val dispatcher = KeyEventDispatcher { e -> keyRouter.dispatch(e) }
        val windowFocusListener = object : WindowAdapter() {
            override fun windowLostFocus(e: WindowEvent) {
                keyRouter.onHostWindowDeactivated()
                pageHasKeys = false
                host.setFocus(false)
            }
        }
        val componentListener = object : ComponentAdapter() {
            override fun componentHidden(e: ComponentEvent) {
                keyRouter.onHostWindowDeactivated()
                pageHasKeys = false
                host.setFocus(false)
            }
        }
        hostWindow?.addWindowFocusListener(windowFocusListener)
        hostWindow?.addComponentListener(componentListener)
        kfm.addKeyEventDispatcher(dispatcher)
        onDispose {
            keyRouter.onDispose()
            pageHasKeys = false
            host.setFocus(false)
            kfm.removeKeyEventDispatcher(dispatcher)
            hostWindow?.removeWindowFocusListener(windowFocusListener)
            hostWindow?.removeComponentListener(componentListener)
        }
    }

    Column(Modifier.fillMaxSize()) {
        val textBtnColors = ButtonDefaults.textButtonColors(contentColor = Tokens.Color.AccentText)
        val primaryBtnColors = ButtonDefaults.buttonColors(
            containerColor = Tokens.Color.Accent,
            contentColor = Tokens.Color.OnAccent,
        )
        // ---- 顶栏 ----
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            TextButton(onClick = { host.goBack() }, enabled = uiState.canGoBack, colors = textBtnColors) { Text("←") }
            TextButton(onClick = { host.goForward() }, enabled = uiState.canGoForward, colors = textBtnColors) { Text("→") }
            TextButton(onClick = { host.reload() }, colors = textBtnColors) { Text("⟳") }
            // 仅当当前域名对应的已挂载源声明了登录地址时显示登录入口
            TextButton(onClick = { host.open("https://$domain/") }, colors = textBtnColors) { Text("首页") }
            app.gamanga.desktop.source.SourceRegistry.loginUrlForDomain(domain)?.let { loginUrl ->
                TextButton(onClick = { host.open(loginUrl) }, colors = textBtnColors) { Text("登录") }
            }
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                singleLine = true,
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp)
                    // 地址栏一拿到焦点就把键盘让回去，否则打字会同时进页面和输入框
                    .onFocusChanged { state ->
                        addressBarFocused = state.isFocused
                        keyRouter.onAddressBarFocusChanged(state.isFocused)
                        if (state.isFocused) {
                            pageHasKeys = false
                            host.setFocus(false)
                        }
                    },
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp),
                placeholder = { Text("输入网址", fontSize = 13.sp) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Tokens.Color.Indicator,
                    unfocusedBorderColor = Tokens.Color.BorderHairline,
                    cursorColor = Tokens.Color.Indicator,
                    focusedTextColor = Tokens.Color.TextPrimary,
                    unfocusedTextColor = Tokens.Color.TextPrimary,
                ),
            )
            Button(
                onClick = {
                    val target = address.trim()
                    if (onLoginCompleted != null &&
                        !target.startsWith("http://", ignoreCase = true) &&
                        !target.startsWith("https://", ignoreCase = true)
                    ) {
                        scope.launch { snackbarHostState.showSnackbar("登录页仅支持 http/https 地址") }
                    } else {
                        host.open(address)
                    }
                },
                colors = primaryBtnColors,
            ) { Text("前往", fontSize = 13.sp) }
            if (onLoginCompleted != null) {
                Button(
                    enabled = !closing,
                    onClick = {
                        if (closing) return@Button
                        closing = true
                        scope.launch {
                            try {
                                val currentUrl = uiState.url.takeIf { it.isNotBlank() && it != "about:blank" } ?: url
                                val cookiesByHost = exportLoginCookiesByHost(currentUrl)
                                onLoginCompleted(currentUrl, cookiesByHost)
                                onClose()
                            } catch (ce: kotlinx.coroutines.CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                snackbarHostState.showSnackbar("完成登录失败：${t.message ?: "未知错误"}")
                            } finally {
                                closing = false
                            }
                        }
                    },
                    colors = primaryBtnColors,
                ) { Text("完成登录", fontSize = 13.sp) }
            } else {
                Button(
                    onClick = {
                        scope.launch {
                            val currentUrl = uiState.url.takeIf { it.isNotBlank() && it != "about:blank" } ?: url
                            val cookies = withContext(Dispatchers.IO) { host.exportCookies(domain) }
                            onCookiesExported(cookies)
                            syncCurrentSessionToPlugins(currentUrl, 1_200)
                            snackbarHostState.showSnackbar("已导出 ${cookies.size} 个 Cookie（$domain）并同步到对应插件")
                        }
                    },
                    colors = primaryBtnColors,
                ) { Text("导出 Cookie", fontSize = 13.sp) }
            }
            TextButton(
                onClick = {
                    if (onLoginCompleted != null) {
                        // CONSTRAINT: Cancel in plugin webview-login mode must never export cookies into global prefs.
                        if (!closing) {
                            closing = true
                            onClose()
                        }
                        return@TextButton
                    }
                    // 关闭时自动导出 cookie：登录一次就长期生效，不用每次记得点「导出 Cookie」。
                    // 但**必须立刻关**：导出最长要等 3 秒，之前把 onClose 放在导出之后，
                    // 用户点了没反应就会连点，每个点击又起一个协程，表现得像"点很多次才响应"。
                    if (closing) return@TextButton
                    closing = true
                    scope.launch {
                        try {
                            val currentUrl = uiState.url.takeIf { it.isNotBlank() && it != "about:blank" } ?: url
                            // 800ms 足够读到已有 cookie；没登录的域不必干等 3 秒
                            val cookies = suspendRunCatching {
                                withContext(Dispatchers.IO) { host.exportCookies(domain, 800) }
                            }.getOrDefault(emptyMap())
                            if (cookies.isNotEmpty()) {
                                runCatching { onCookiesExported(cookies) }
                            }
                            syncCurrentSessionToPlugins(currentUrl, 800)
                        } finally {
                            closing = false
                            onClose()
                        }
                    }
                },
                colors = textBtnColors,
            ) { Text(if (closing) "关闭中…" else "✕") }
        }
        // 进度条别一直转（实测在跑，不知道有什么没加载」）：
        // 站点常有永不结束的统计/广告请求，isLoading 可能长期为 true。超过 15 秒就
        // 换成一句可读的提示，让用户知道「不是卡死，是某个资源没回来」。
        var slowLoading by remember { mutableStateOf(false) }
        LaunchedEffect(uiState.isLoading) {
            slowLoading = false
            if (uiState.isLoading) {
                delay(15_000)
                slowLoading = true
            }
        }
        if (uiState.isLoading && !slowLoading) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(2.dp),
                color = Tokens.Color.Indicator,
                trackColor = Tokens.Color.BgSunken,
            )
        } else if (slowLoading) {
            Text(
                "页面仍在加载（站点有资源未响应，通常不影响使用；点不动时先看这里）",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp)
            )
        }

        interceptedDownload?.let { (dlUrl, dlName) ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.secondaryContainer)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "内置浏览器不支持直接下载「${dlName.ifBlank { "该文件" }}」",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        val safeUri = sanitizeExternalBrowserUrl(dlUrl)
                        if (safeUri != null) {
                            scope.launch(Dispatchers.IO) {
                                runCatching { java.awt.Desktop.getDesktop().browse(safeUri) }
                            }
                        }
                        host.dismissInterceptedDownload()
                    },
                    colors = textBtnColors,
                ) { Text("用系统浏览器下载", fontSize = 12.sp) }
                TextButton(onClick = { host.dismissInterceptedDownload() }, colors = textBtnColors) { Text("关闭", fontSize = 12.sp) }
            }
        }

        // ---- OSR 画面 + 输入转发 ----
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Tokens.Color.BgElevatedSolid)
                .onSizeChanged { size: IntSize ->
                    canvasSize = size
                    host.resize(size.width, size.height)
                }
        ) {
            // CONSTRAINT: JCEF OSR 离屏画布本身不持有 AWT InputMethodRequests，Windows IMM/TSF 不会激活中文输入法；
            // 由跟随点击坐标定位的透明 1dp BasicTextField 承载焦点并激活系统 IME（候选窗锚定在输入框下方），
            // 上屏字符经 BrowserImeDeduplicator 跨通道去重，杜绝与 AWT KEY_TYPED 重复上屏。
            // CONSTRAINT: Reset non-empty committed IME text via LaunchedEffect state diff rather than key()
            // recreation so EditProcessor clears residual buffers without unmounting BasicTextField or dropping focus.
            LaunchedEffect(imeFieldValue) {
                if (imeFieldValue.composition == null && imeFieldValue.text.isNotEmpty()) {
                    imePendingClearText = ""
                    imeFieldValue = TextFieldValue("")
                }
            }
            BasicTextField(
                value = imeFieldValue,
                onValueChange = { next ->
                    if (next.composition != null) {
                        imeComposingFlag.set(true)
                        imeFieldValue = next
                    } else {
                        imeComposingFlag.set(false)
                        val committed = diffCommittedImeText(imePendingClearText, next.text)
                        if (committed.isNotEmpty() && keyRouter.pageHasKeys) {
                            val now = System.currentTimeMillis()
                            if (textDeduplicator.shouldForwardCommit(committed)) {
                                for (ch in committed) {
                                    if (textDeduplicator.shouldForward(BrowserTextChannel.IME_COMMIT, ch)) {
                                        host.sendKeyEvent(
                                            KeyEvent(
                                                imeDummy,
                                                KeyEvent.KEY_TYPED,
                                                now,
                                                0,
                                                KeyEvent.VK_UNDEFINED,
                                                ch,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                        if (next.text.isNotEmpty()) {
                            imePendingClearText = next.text
                            imeFieldValue = TextFieldValue(
                                text = next.text,
                                selection = androidx.compose.ui.text.TextRange(next.text.length),
                            )
                        } else if (imeFieldValue.text.isNotEmpty() || imeFieldValue.composition != null) {
                            imePendingClearText = ""
                            imeFieldValue = TextFieldValue("")
                        }
                    }
                },
                modifier = Modifier
                    .offset { imeAnchorOffset }
                    .size(1.dp)
                    .alpha(0f)
                    .focusRequester(focusRequester)
                    .onFocusChanged { state ->
                        keyRouter.onCanvasFocusChanged(state.isFocused)
                        pageHasKeys = keyRouter.pageHasKeys
                        host.setFocus(state.isFocused)
                        if (!state.isFocused) {
                            imeComposingFlag.set(false)
                            imePendingClearText = ""
                            textDeduplicator.clear()
                            if (imeFieldValue.text.isNotEmpty() || imeFieldValue.composition != null) {
                                imeFieldValue = TextFieldValue("")
                            }
                        }
                    },
            )
            BrowserCanvas(host, focusRequester, onPagePress = { pos ->
                val yOffsetPx = with(density) { 18.dp.toPx() }
                val maxX = (canvasSize.width - 1).coerceAtLeast(0)
                val maxY = (canvasSize.height - 1).coerceAtLeast(0)
                imeAnchorOffset = IntOffset(
                    pos.x.roundToInt().coerceIn(0, maxX),
                    (pos.y + yOffsetPx).roundToInt().coerceIn(0, maxY),
                )
                addressBarFocused = false
                keyRouter.onPagePress()
                pageHasKeys = true
                host.setFocus(true)
            })
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp)
            )
        }
    }
}

/**
 * 绘制浏览器帧并转发指针事件。帧按「画布像素 : 浏览器像素」映射坐标。
 */
@Composable
private fun BrowserCanvas(
    host: JcefWebViewHost,
    focusRequester: FocusRequester,
    onPagePress: (Offset) -> Unit
) {
    // java.awt.Component 是抽象类；事件源只需非 null 的具体 Component
    val dummy = remember { Canvas() }
    var lastButton by remember { mutableStateOf(MouseEvent.BUTTON1) }

    // 帧由 CEF 线程推入 StateFlow，Compose 只在真有新帧时重组/呈现。
    // 早期用「帧序号 + 每 vsync 轮询」，在 240Hz 屏上等于每秒逼出 240 次无意义呈现，
    // 与 CEF 的 paint 节奏拍频，是 G-Sync 闪烁的来源之一。
    val frame by host.frameFlow.collectAsState()

    if (frame != null) {
        androidx.compose.foundation.Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(host) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull() ?: continue
                            val pos = change.position
                            // 每次事件取当前帧尺寸：窗口放大/缩小后帧尺寸会变，
                            // 沿用启动时的尺寸会让坐标整体错位（点不到想要的元素）
                            val img = host.frame()
                            val metrics = host.frameMetrics.value
                            val bw = (img?.width ?: metrics.width).coerceAtLeast(1)
                            val bh = (img?.height ?: metrics.height).coerceAtLeast(1)
                            val bx = (pos.x * bw / size.width).toInt().coerceIn(0, bw - 1)
                            val by = (pos.y * bh / size.height).toInt().coerceIn(0, bh - 1)
                            val modifiers = modifiersOf(event.keyboardModifiers)

                            val id: Int
                            val button: Int
                            when {
                                event.type == PointerEventType.Press -> {
                                    // 点击画布即抢焦点（从地址栏等抢回），否则键盘事件到不了页面
                                    focusRequester.requestFocus()
                                    onPagePress(pos)
                                    button = awtButton(event.buttons)
                                    lastButton = button
                                    id = MouseEvent.MOUSE_PRESSED
                                }

                                event.type == PointerEventType.Release -> {
                                    button = lastButton
                                    id = MouseEvent.MOUSE_RELEASED
                                }

                                event.type == PointerEventType.Scroll -> {
                                    // **单位坑**：Compose 桌面端 scrollDelta.y 的单位是「行」
                                    // （实测一格滚轮 = 1.0），而 JCEF 把 `rotation × amount`
                                    // 当**像素增量**（实测一格 ≈ 0.83px）。所以必须乘 120，
                                    // 才能还原成一格 ≈ 100px 的正常手感；
                                    // 直接拿 dy 当 rotation 的话每格只挪不到 1px = "滚不动"。
                                    val dy = change.scrollDelta.y
                                    val dx = change.scrollDelta.x
                                    val now = System.currentTimeMillis()
                                    if (dy != 0f) {
                                        val rot = (-dy * LINES_TO_PIXELS).roundToInt().let { r ->
                                            if (r == 0) (if (dy > 0) -1 else 1) else r
                                        }
                                        host.sendWheelEvent(
                                            MouseWheelEvent(
                                                dummy, MouseEvent.MOUSE_WHEEL, now,
                                                modifiers, bx, by, 0, false,
                                                MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, rot
                                            )
                                        )
                                    }
                                    if (dx != 0f) {
                                        val rotX = (-dx * LINES_TO_PIXELS).roundToInt().let { r ->
                                            if (r == 0) (if (dx > 0) -1 else 1) else r
                                        }
                                        host.sendWheelEvent(
                                            MouseWheelEvent(
                                                dummy, MouseEvent.MOUSE_WHEEL, now,
                                                modifiers or InputEvent.SHIFT_DOWN_MASK, bx, by, 0, false,
                                                MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, rotX
                                            )
                                        )
                                    }
                                    continue
                                }

                                change.pressed -> {
                                    button = lastButton
                                    id = MouseEvent.MOUSE_DRAGGED
                                }

                                else -> {
                                    button = MouseEvent.NOBUTTON
                                    id = MouseEvent.MOUSE_MOVED
                                }
                            }
                            // 按下/拖动必须把「哪个键按着」写进 modifiersEx：Chromium 靠它判断
                            // 这是一次拖拽而不是移动，缺了它拖动滚动条滑块时页面完全不动
                            // （只能点轨道跳位置）。
                            val withButtons = if (id == MouseEvent.MOUSE_PRESSED || id == MouseEvent.MOUSE_DRAGGED) {
                                modifiers or InputEvent.getMaskForButton(button)
                            } else {
                                modifiers
                            }
                            host.sendMouseEvent(
                                MouseEvent(
                                    dummy, id, System.currentTimeMillis(),
                                    withButtons, bx, by, 1, false, button
                                )
                            )
                        }
                    }
                }
        ) {
            val current = frame ?: return@Canvas
            val dstW = size.width.roundToInt().coerceAtLeast(1)
            val dstH = size.height.roundToInt().coerceAtLeast(1)
            val filterQuality = if (current.width == dstW && current.height == dstH) {
                FilterQuality.None
            } else {
                FilterQuality.Low
            }
            drawImage(image = current, dstSize = IntSize(dstW, dstH), filterQuality = filterQuality)
        }
    } else {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(32.dp), color = Tokens.Color.Indicator)
        }
    }
}

/** Compose 的「行」→ CEF 的「像素」换算系数（一格 ≈ 1 行 ≈ 100px）。 */
private const val LINES_TO_PIXELS = 120f

private fun awtButton(buttons: androidx.compose.ui.input.pointer.PointerButtons): Int = when {
    buttons.isPrimaryPressed -> MouseEvent.BUTTON1
    buttons.isSecondaryPressed -> MouseEvent.BUTTON3
    buttons.isTertiaryPressed -> MouseEvent.BUTTON2
    else -> MouseEvent.BUTTON1
}

private fun modifiersOf(m: androidx.compose.ui.input.pointer.PointerKeyboardModifiers): Int {
    var mask = 0
    if (m.isShiftPressed) mask = mask or InputEvent.SHIFT_DOWN_MASK
    if (m.isCtrlPressed) mask = mask or InputEvent.CTRL_DOWN_MASK
    if (m.isAltPressed) mask = mask or InputEvent.ALT_DOWN_MASK
    if (m.isMetaPressed) mask = mask or InputEvent.META_DOWN_MASK
    return mask
}

/**
 * 内嵌浏览器 AWT 按键路由器：严格按宿主窗口身份、真实画布焦点、全局快捷键与输入法优先级判定是否转发给 CEF。
 */
internal class BrowserKeyRouter(
    private val hostWindow: Window?,
    private val resolveWindow: (KeyEvent) -> Window?,
    private val isHostWindowActive: () -> Boolean,
    private val isShortcutCaptureActive: () -> Boolean = { ShortcutStore.captureCallback != null },
    private val isBossKeyEvent: (KeyEvent) -> Boolean = {
        it.id == KeyEvent.KEY_PRESSED && ShortcutStore.matchAwt(it) == ShortcutAction.BOSS_KEY
    },
    private val isImeComposing: () -> Boolean = { false },
    private val onForwardKey: (KeyEvent) -> Unit,
) {
    @Volatile
    var overlayActive: Boolean = true
        private set

    @Volatile
    var pageHasKeys: Boolean = false
        private set

    @Volatile
    var canvasHasFocus: Boolean = false
        private set

    @Volatile
    var addressBarFocused: Boolean = false
        private set

    fun resetOwnership() {
        pageHasKeys = false
        canvasHasFocus = false
    }

    fun onAddressBarFocusChanged(focused: Boolean) {
        addressBarFocused = focused
        if (focused) {
            pageHasKeys = false
        }
    }

    fun onCanvasFocusChanged(focused: Boolean) {
        canvasHasFocus = focused
        if (!focused) {
            pageHasKeys = false
        } else if (!addressBarFocused) {
            pageHasKeys = true
        }
    }

    fun onPagePress() {
        addressBarFocused = false
        canvasHasFocus = true
        pageHasKeys = true
    }

    fun onHostWindowDeactivated() {
        resetOwnership()
    }

    fun onDispose() {
        overlayActive = false
        resetOwnership()
    }

    fun dispatch(e: KeyEvent): Boolean {
        val isKey = e.id == KeyEvent.KEY_PRESSED ||
            e.id == KeyEvent.KEY_RELEASED ||
            e.id == KeyEvent.KEY_TYPED
        if (!isKey) return false
        if (!overlayActive || !pageHasKeys || !canvasHasFocus || addressBarFocused) return false

        // 快捷键录制与老板键始终优先于浏览器画布转发。
        if (isShortcutCaptureActive() || isBossKeyEvent(e)) return false

        // CONSTRAINT: 严格校验事件所属窗口与宿主窗口同一性，防止多窗口场景下全局 KeyEventDispatcher 窃取其他窗口按键。
        val host = hostWindow ?: return false
        val eventWindow = resolveWindow(e) ?: return false
        if (eventWindow !== host || !isHostWindowActive()) return false

        // 输入法组合键（VK_PROCESSKEY = 229）及预编辑期：组合态 KEY_TYPED 直接消费，避免尾帧字符漏进 BasicTextField 后重复上屏。
        if (isImeComposing()) {
            return e.id == KeyEvent.KEY_TYPED
        }
        if (e.id != KeyEvent.KEY_TYPED && e.keyCode == VK_PROCESSKEY) return false

        // 文本只走 KEY_TYPED（带最终字符），KEY_PRESSED/RELEASED 仅转发非可打印控制键或带命令修饰键的组合。
        if (e.id != KeyEvent.KEY_TYPED) {
            val printable = e.keyChar != KeyEvent.CHAR_UNDEFINED &&
                !Character.isISOControl(e.keyChar)
            val withCommandKey = e.modifiersEx and
                (InputEvent.CTRL_DOWN_MASK or InputEvent.ALT_DOWN_MASK or InputEvent.META_DOWN_MASK) != 0
            if (printable && !withCommandKey) return false
        }

        onForwardKey(e)
        return true
    }

    companion object {
        internal const val VK_PROCESSKEY = 229
    }
}

internal enum class BrowserTextChannel {
    AWT_KEY_TYPED,
    IME_COMMIT,
}

/**
 * 跨通道文本上屏去重器：Windows IME 上屏时 AWT KEY_TYPED 与 Compose BasicTextField.onValueChange
 * 可能同时投递同一串字符，按短时间窗口配对消费一次，既防重复上屏又保留合法连打（如「哈哈」「111」）。
 */
internal class BrowserImeDeduplicator(
    private val windowMs: Long = 450L,
    private val trailingCommitWindowMs: Long = 90L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class Entry(val ch: Char, val ts: Long)

    private val awtRecent = ArrayDeque<Entry>()
    private val imeRecent = ArrayDeque<Entry>()
    private var lastCommitText: String = ""
    private var lastCommitTs: Long = -1L

    /** 拦截同一输入法提交在极短窗口内的重复回放（如 TSF/RDP 尾随空事件重放未清缓冲）。 */
    @Synchronized
    fun shouldForwardCommit(text: String): Boolean {
        if (text.isEmpty()) return false
        val now = nowMs()
        if (text.length > 1 && text == lastCommitText && lastCommitTs >= 0L && (now - lastCommitTs) <= trailingCommitWindowMs) {
            return false
        }
        lastCommitText = text
        lastCommitTs = now
        return true
    }

    @Synchronized
    fun shouldForward(channel: BrowserTextChannel, ch: Char): Boolean {
        val now = nowMs()
        prune(awtRecent, now)
        prune(imeRecent, now)
        val other = if (channel == BrowserTextChannel.AWT_KEY_TYPED) imeRecent else awtRecent
        val self = if (channel == BrowserTextChannel.AWT_KEY_TYPED) awtRecent else imeRecent
        val idx = other.indexOfFirst { it.ch == ch }
        if (idx >= 0) {
            other.removeAt(idx)
            return false
        }
        self.addLast(Entry(ch, now))
        if (self.size > 64) {
            self.removeFirst()
        }
        return true
    }

    @Synchronized
    fun clear() {
        awtRecent.clear()
        imeRecent.clear()
        lastCommitText = ""
        lastCommitTs = -1L
    }

    private fun prune(queue: ArrayDeque<Entry>, now: Long) {
        while (queue.isNotEmpty() && now - queue.first().ts > windowMs) {
            queue.removeFirst()
        }
    }
}

private data class BrowserSessionSnapshot(
    val landedUrl: String?,
    val cookiesByUrl: Map<String, List<app.gamanga.desktop.core.webview.ExportedCefCookie>>,
    val userAgent: String?,
)

/** 计算无 preedit 提交期间的新增文本，防止异步清空前连续按键重复转发旧前缀。 */
internal fun diffCommittedImeText(previousPending: String, nextText: String): String = when {
    previousPending.isNotEmpty() && nextText.startsWith(previousPending) -> nextText.removePrefix(previousPending)
    previousPending.isNotEmpty() && previousPending.startsWith(nextText) -> ""
    else -> nextText
}

/** 仅允许标准 http/https URL 交由系统浏览器打开，阻断 file://、UNC 与自定义危险协议。 */
internal fun sanitizeExternalBrowserUrl(rawUrl: String): java.net.URI? {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return null
    val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    if (uri.host.isNullOrBlank()) return null
    return uri
}
