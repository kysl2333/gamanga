package app.gamanga.desktop.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import app.gamanga.desktop.core.BossKeyTray
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.ShortcutAction
import app.gamanga.desktop.model.ShortcutStore
import app.gamanga.desktop.source.LocalArchiveContainer
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.browserUrl
import app.gamanga.desktop.source.domainOf
import app.gamanga.desktop.brandPainter
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.ReaderScreen
import app.gamanga.desktop.ui.ReaderTarget
import app.gamanga.desktop.ui.detail.CoverPreviewRequest
import app.gamanga.desktop.ui.detail.DetailCoverPreview
import app.gamanga.desktop.ui.detail.LocalCoverPreview
import app.gamanga.desktop.ui.shell.LocalComposeWindow
import app.gamanga.desktop.ui.theme.AppTheme
import app.gamanga.desktop.ui.theme.Tokens
import java.awt.Dimension
import java.awt.Frame
import javax.swing.SwingUtilities

/**
 * 阅读器独立窗口管理：主界面可同时打开多个阅读器窗口，各窗口状态互不干扰。
 *
 * ## 实现方式
 *
 * Compose Desktop 的 `application { }` 里可以放任意多个 `Window`。所以这里只维护
 * 一个**全局可观察列表** [open]：`main()` 在 `application` 作用域里遍历它，
 * 每个条目渲染一个 [ReaderWindowHost]。开/关窗口 = 往列表里加/删一条，
 * 组合器自己会增删对应的真实窗口。
 *
 * **每个条目各自持有 target**：`ReaderScreen` 内部的 `index` / `pages` / `listState`
 * 全是 `remember` 出来的实例级状态，所以两个窗口看同一本书也互不影响。
 *
 * ## 为什么回调从这里过一道
 *
 * 「用浏览器查看」「登录提额度」要把内嵌浏览器盖在**主窗口**上（阅读器窗口里没有
 * 浏览器层）。所以 [launch] 收一个 `onOpenBrowser` 回调，由调用方（`GamangaApp`）
 * 闭包捕获主窗口的 `browserTarget` 状态。
 */
class ReaderWindowEntry internal constructor(
    val id: Long,
    val target: ReaderTarget,
    val onOpenBrowser: (url: String, domain: String) -> Unit,
    val onReturnToShelf: () -> Unit = {},
    val originWindow: java.awt.Window? = null,
)

object ReaderWindows {

    val open = mutableStateListOf<ReaderWindowEntry>()

    private val activeChapterIdsByWindow = java.util.concurrent.ConcurrentHashMap<Long, String>()

    fun updateActiveChapter(windowId: Long, chapterLocalId: String?) {
        if (chapterLocalId.isNullOrBlank()) activeChapterIdsByWindow.remove(windowId)
        else activeChapterIdsByWindow[windowId] = chapterLocalId
    }

    fun activeChapterLocalIds(): Set<String> = buildSet {
        addAll(activeChapterIdsByWindow.values)
        open.forEach { entry ->
            val localId = entry.target.localMangaId ?: return@forEach
            val ch = entry.target.chapters.getOrNull(entry.target.startIndex) ?: return@forEach
            add("$localId#${ch.id}")
        }
    }

    @Volatile
    private var lastClosedAtNanos: Long = 0L

    fun closedWithinMs(windowMs: Long): Boolean {
        val t = lastClosedAtNanos
        if (t == 0L) return false
        val elapsed = System.nanoTime() - t
        return elapsed in 0L until windowMs * 1_000_000L
    }

    @Volatile
    private var mainWindowWidthDp: Int = 1408

    @Volatile
    private var mainWindowHeightDp: Int = 939

    @Volatile
    var onAllClosed: (() -> Unit)? = null

    fun updateMainWindowSize(widthDp: Int, heightDp: Int) {
        if (widthDp > 0 && heightDp > 0) {
            mainWindowWidthDp = widthDp
            mainWindowHeightDp = heightDp
        }
    }

    internal fun computeInitialWindowSize(): Pair<Int, Int> {
        val usable = runCatching {
            java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        }.getOrNull()
        val targetW = (mainWindowWidthDp - 80).coerceAtLeast(960)
        val targetH = (mainWindowHeightDp - 54).coerceAtLeast(680)
        val maxW = usable?.width?.let { (it * 0.90f).toInt().coerceAtLeast(960) }
        val maxH = usable?.height?.let { (it * 0.90f).toInt().coerceAtLeast(680) }
        val w = if (maxW != null) targetW.coerceAtMost(maxW) else targetW
        val h = if (maxH != null) targetH.coerceAtMost(maxH) else targetH
        return w to h
    }

    private var nextId = 1L

    fun launch(
        target: ReaderTarget,
        onReturnToShelf: () -> Unit = {},
        originWindow: java.awt.Window? = null,
        onOpenBrowser: (url: String, domain: String) -> Unit,
    ): Long {
        ImageCache.cancelIdleNativeReclaim()
        val entry = ReaderWindowEntry(nextId++, target, onOpenBrowser, onReturnToShelf, originWindow)
        open += entry
        return entry.id
    }

    internal fun resolvePostCloseWindow(
        closedOrigin: java.awt.Window?,
        remainingOpenCount: Int,
    ): java.awt.Window? {
        if (remainingOpenCount > 0) return null
        return closedOrigin?.takeIf { it.isDisplayable && it.isVisible }
    }

    /**
     * 全部阅读器窗口关闭后的统一内存卸载收口。
     * CONSTRAINT: 保留 PageCache（保护限额插件源的每日图片票据配额）与 coverPool（书架封面秒开）。
     */
    internal fun onAllReadersClosedCleanup() {
        app.gamanga.desktop.core.upscale.MangaUpscaleService.clearCache()
        InpaintPatchBitmapCache.clear()
        app.gamanga.desktop.core.translate.LocalOcrClient.shutdown()
        ImageCache.trimPagesForIdle()
        LocalArchiveContainer.trimForIdleAsync()
    }

    fun close(id: Long) {
        lastClosedAtNanos = System.nanoTime()
        activeChapterIdsByWindow.remove(id)
        val idx = open.indexOfFirst { it.id == id }
        val closedEntry = if (idx >= 0) open.removeAt(idx) else null
        if (open.isEmpty()) {
            onAllReadersClosedCleanup()
            if (closedEntry != null) {
                val restoreOrigin = resolvePostCloseWindow(closedEntry.originWindow, open.size)
                if (restoreOrigin != null) {
                    activateWindow(restoreOrigin)
                } else {
                    onAllClosed?.invoke()
                }
            }
        }
    }

    fun closeAll() {
        lastClosedAtNanos = System.nanoTime()
        activeChapterIdsByWindow.clear()
        open.clear()
        onAllReadersClosedCleanup()
    }

    /**
     * 还原最小化并将目标窗口激活置前。
     *
     * CONSTRAINT: Windows 下单纯 `toFront()` 常被 Foreground Lock 拦在任务栏闪烁而不置顶；
     * 在当前同进程窗口仍持前台焦点时先解除 ICONIFIED 并短暂切 `isAlwaysOnTop` 再恢复，可稳定拉至最前。
     */
    fun activateWindow(window: java.awt.Window?) {
        if (window == null) return
        val bringToFront = Runnable {
            runCatching {
                if (window is Frame && (window.extendedState and Frame.ICONIFIED) != 0) {
                    window.extendedState = window.extendedState and Frame.ICONIFIED.inv()
                }
                if (!window.isVisible) window.isVisible = true
                val prevTop = window.isAlwaysOnTop
                if (!prevTop) {
                    window.isAlwaysOnTop = true
                    window.toFront()
                    window.isAlwaysOnTop = false
                } else {
                    window.toFront()
                }
                window.requestFocus()
            }
        }
        if (SwingUtilities.isEventDispatchThread()) {
            bringToFront.run()
            SwingUtilities.invokeLater {
                runCatching {
                    window.toFront()
                    window.requestFocus()
                }
            }
        } else {
            SwingUtilities.invokeLater(bringToFront)
        }
    }
}

/**
 * 一个阅读器窗口。
 *
 * 外观与主窗口一致：**无系统边框 + 透明 + 12dp 圆角 + 3dp 静态阴影**（见 `Main.kt`
 * 里 Chrome 的注释，两边是同一套参数）。所以阅读器窗口也要自带拖拽把手（在
 * [app.gamanga.desktop.ui.reader.ReaderBar] 的空白区里）和关闭键（顶栏那颗 ✕）。
 *
 * 尺寸：初始 1180×820，最小 720×480。每多开一个往下右各错 30px，避免完全重叠。
 */
@Composable
fun ReaderWindowHost(entry: ReaderWindowEntry, repository: LibraryRepository) {
    // 窗口状态必须在这里 remember：entry 是普通数据类，拿不到 Compose 的 rememberWindowState。
    // key = entry.id 由调用方保证（见 main() 里的 `key(entry.id)`）。
    val (initW, initH) = remember(entry.id) { ReaderWindows.computeInitialWindowSize() }
    val state = rememberWindowState(
        width = initW.dp,
        height = initH.dp,
        position = WindowPosition(androidx.compose.ui.Alignment.Center),
    )
    Window(
        onCloseRequest = { ReaderWindows.close(entry.id) },
        state = state,
        visible = !BossKeyTray.hidden,
        title = "${entry.target.title} · Gaaa漫画",
        undecorated = true,
        transparent = true,
        // 任务栏/Alt+Tab 窗口图标，与主窗口复用同一张 512 方图，避免 Windows 显示空白图标。
        icon = brandPainter("brand/logo-mark-512.png"),
        onPreviewKeyEvent = { e ->
            if (ShortcutStore.captureCallback == null && ShortcutStore.match(e) == ShortcutAction.BOSS_KEY) {
                BossKeyTray.toggle()
                true
            } else {
                false
            }
        },
    ) {
        androidx.compose.runtime.DisposableEffect(window) {
            onDispose { ReaderFullscreen.forget(window) }
        }
        LaunchedEffect(Unit) {
            // 透明底 + 最小尺寸：AWT 默认浅灰会在圆角外露出一圈
            window.background = java.awt.Color(0, 0, 0, 0)
            window.minimumSize = Dimension(720, 480)
            // 多开时错位叠放（第一个不动，之后每个往右下挪 30px）
            val offset = (ReaderWindows.open.indexOfFirst { it.id == entry.id }).coerceAtLeast(0) * 30
            if (offset > 0) {
                val loc = window.location
                window.setLocation(loc.x + offset, loc.y + offset)
            }
        }
        var coverPreview by remember { mutableStateOf<CoverPreviewRequest?>(null) }
        androidx.compose.runtime.CompositionLocalProvider(
            LocalComposeWindow provides window,
            LocalCoverPreview provides { coverPreview = it },
        ) {
            AppTheme {
                Box(Modifier.fillMaxSize()) {
                    ReaderWindowSurface(entry = entry, repository = repository, window = window)
                    coverPreview?.let { req ->
                        DetailCoverPreview(
                            request = req,
                            onDismiss = { coverPreview = null },
                        )
                    }
                }
            }
        }
    }
}

/**
 * 窗口内容（全屏感知的圆角/阴影外框 + [ReaderScreen]）。
 *
 * **为什么单独一个 Composable**：`window` 只有 `Window { }` 的内容 lambda 里才有
 * （`FrameWindowScope`），而"要不要收圆角"取决于 `ReaderFullscreen` 的状态——
 * 状态在组合期读，window 也只能在内容里拿，两者必须在同一层。
 */
@Composable
private fun ReaderWindowSurface(
    entry: ReaderWindowEntry,
    repository: LibraryRepository,
    window: java.awt.Window,
) {
    // 全屏时窗口矩形就是屏幕矩形，圆角/阴影边距必须收成 0——否则屏幕四角会露出桌面，
    // 看起来像"窗口没铺满"。
    //
    // **这里刻意不做过渡**：`padding` 逐帧变化等于逐帧重新布局，
    // 内容区那张 3000×4000 的扫描图会跟着逐帧重新 Fit 一次——和"全屏动画"是同一个病。
    // 用户要的是「一下就变成全屏」，所以圆角跟着矩形一起瞬间收掉。
    val fullscreen = ReaderFullscreen.isFullscreen(window)
    val inset = if (fullscreen) 0.dp else 4.dp
    val radius = if (fullscreen) 0.dp else 12.dp
    val shape = RoundedCornerShape(radius)

    Box(
        Modifier
            .fillMaxSize()
            .padding(inset)
            .shadow(
                elevation = if (fullscreen) 0.dp else 3.dp,
                shape = shape,
                clip = false,
                ambientColor = Color(0x4D000000),
                spotColor = Color(0x8A000000),
            )
            .clip(shape)
            .background(Tokens.Color.ReaderBg)
            .border(if (fullscreen) 0.dp else 1.dp, Color(0x14FFFFFF), shape)
    ) {
        ReaderScreen(
            target = entry.target,
            repository = repository,
            onClose = { ReaderWindows.close(entry.id) },
            onActiveChapterChanged = { chLocalId ->
                ReaderWindows.updateActiveChapter(entry.id, chLocalId)
            },
            onReturnToShelf = {
                // CONSTRAINT: 先激活主窗口再关闭阅读器窗口，避免关窗瞬间系统把前台焦点转给其他应用。
                entry.onReturnToShelf()
                ReaderWindows.close(entry.id)
            },
            onOpenBrowser = {
                browserUrl(entry.target.type, entry.target.sourceMangaId)?.let { url ->
                    entry.onOpenBrowser(url, domainOf(entry.target.type))
                }
            },
            // 若来源声明了登录入口，配额错误时直送对应登录页
            onOpenLogin = SourceRegistry.loginUrlForDomain(domainOf(entry.target.type))
                ?.let { loginUrl ->
                    { entry.onOpenBrowser(loginUrl, domainOf(entry.target.type)) }
                },
        )
    }
}

/** 在 `application { }` 里铺开所有阅读器窗口（`main()` 只调这一处）。 */
@Composable
fun ReaderWindowLayer(repository: LibraryRepository) {
    ReaderWindows.open.forEach { entry ->
        key(entry.id) { ReaderWindowHost(entry, repository) }
    }
}
