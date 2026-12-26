package app.gamanga.desktop.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import app.gamanga.desktop.model.ShortcutAction
import app.gamanga.desktop.model.ShortcutStore
import app.gamanga.desktop.ui.theme.AppThemeStore
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsConfiguration
import java.awt.GraphicsEnvironment
import java.awt.Image
import java.awt.Insets
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.TrayIcon
import java.awt.Window
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.geom.Line2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import javax.swing.JDialog
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * 系统托盘图标句柄：用于在移除或清理阶段释放底层托盘图标与弹出菜单窗口。
 */
internal interface TrayIconHandle {
    fun dispose()
}

/**
 * 系统托盘适配器：隔离 AWT SystemTray，便于在单元测试中覆盖不支持、注册失败与复用路径。
 */
internal interface SystemTrayAdapter {
    fun isSupported(): Boolean
    fun addIcon(onRestore: () -> Unit, onExit: () -> Unit): TrayIconHandle
}

/**
 * 系统托盘与窗口隐藏控制器：隐藏主窗口与所有独立阅读器窗口至系统托盘，支持左键点击或中文弹出菜单恢复/退出。
 */
object BossKeyTray {

    var hidden by mutableStateOf(false)
        private set

    @Volatile
    var trayEnabled: Boolean = false
        private set

    var closeToTray: Boolean
        get() = trayEnabled
        set(value) {
            setTrayEnabled(value)
        }

    @Volatile
    private var disposed: Boolean = false
    @Volatile
    private var adapter: SystemTrayAdapter = AwtSystemTrayAdapter
    private val trayLock = Any()
    private var activeHandle: TrayIconHandle? = null
    private var exitHandler: (() -> Unit)? = null
    private var restoreHandler: (() -> Unit)? = null

    fun installExitHandler(onExit: () -> Unit) {
        exitHandler = onExit
    }

    fun setTrayEnabled(enabled: Boolean, onRestore: (() -> Unit)? = null) {
        if (onRestore != null) restoreHandler = onRestore
        trayEnabled = enabled
        if (enabled) {
            ensureTrayIcon()
        } else if (!hidden) {
            removeTrayIcon()
        }
    }

    fun canUseTray(): Boolean = runCatching { adapter.isSupported() }.getOrDefault(false)

    fun hide(onRestore: () -> Unit = {}): Boolean {
        if (disposed || !canUseTray()) return false
        val previousRestoreHandler = restoreHandler
        restoreHandler = onRestore
        // CONSTRAINT: 必须在托盘图标实际注册成功后才将 hidden 置为 true，
        // 避免托盘注册失败时主窗口已被隐藏且用户无法找回。
        if (!ensureTrayIcon()) {
            restoreHandler = previousRestoreHandler
            return false
        }
        if (!hidden) {
            hidden = true
        }
        return true
    }

    fun toggle(onRestore: () -> Unit = {}) {
        if (!hidden) {
            hide(onRestore)
        } else {
            restore()
        }
    }

    fun restore() {
        val wasHidden = hidden
        hidden = false
        if (!trayEnabled) {
            removeTrayIcon()
        }
        // CONSTRAINT: 从隐藏态恢复时由 Main.kt 的 LaunchedEffect(BossKeyTray.hidden) 等待首帧提交后再置前，
        // 避免 AWT 同步 setVisible(true) 抢跑于 Compose 绘制前闪现旧缓存画面。
        if (!wasHidden && trayEnabled) {
            restoreHandler?.invoke()
        }
    }

    fun dispose(keepHidden: Boolean = false) {
        disposed = true
        trayEnabled = false
        if (!keepHidden) {
            hidden = false
        }
        removeTrayIcon()
        exitHandler = null
        restoreHandler = null
    }

    internal fun resetForTest(customAdapter: SystemTrayAdapter = AwtSystemTrayAdapter) {
        removeTrayIcon()
        disposed = false
        trayEnabled = false
        hidden = false
        exitHandler = null
        restoreHandler = null
        adapter = customAdapter
    }

    private fun triggerExit() {
        val handler = exitHandler
        // CONSTRAINT: 退出时严禁将 hidden 重置为 false，避免 exitApplication 收尾前主窗口闪现；
        // 且必须先取出 handler 再清理状态。
        dispose(keepHidden = true)
        runOnEdt { handler?.invoke() }
    }

    internal fun ensureTrayIcon(): Boolean {
        if (disposed || !canUseTray()) return false
        synchronized(trayLock) {
            if (disposed) return false
            if (activeHandle != null) return true
        }
        val created = runCatching {
            adapter.addIcon(
                onRestore = { restore() },
                onExit = { triggerExit() },
            )
        }.onFailure {
            AppLog.w("BossKeyTray", "add tray icon failed", it)
        }.getOrNull() ?: return false

        val shouldKeep = synchronized(trayLock) {
            if (disposed || activeHandle != null) {
                false
            } else {
                activeHandle = created
                true
            }
        }
        if (!shouldKeep) {
            runCatching { created.dispose() }
            return synchronized(trayLock) { !disposed && activeHandle != null }
        }
        return true
    }

    private fun resolveTrayMenuFont(): Font {
        val candidate = Font("Microsoft YaHei UI", Font.PLAIN, 12)
        return if (candidate.canDisplay('显') && candidate.canDisplay('退')) {
            candidate
        } else {
            Font(Font.SANS_SERIF, Font.PLAIN, 12)
        }
    }

    private fun removeTrayIcon() {
        val current = synchronized(trayLock) {
            activeHandle.also { activeHandle = null }
        }
        if (current != null) {
            runCatching { current.dispose() }
        }
    }

    private object AwtSystemTrayAdapter : SystemTrayAdapter {
        override fun isSupported(): Boolean = runCatching { SystemTray.isSupported() }.getOrDefault(false)

        override fun addIcon(onRestore: () -> Unit, onExit: () -> Unit): TrayIconHandle = runOnEdtSync {
            val tray = SystemTray.getSystemTray()
            val rawImg = loadTrayImage() ?: BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
            val size = tray.trayIconSize
            val scaled = rawImg.getScaledInstance(
                size.width.coerceAtLeast(16),
                size.height.coerceAtLeast(16),
                Image.SCALE_SMOOTH,
            )

            val menuFont = resolveTrayMenuFont()
            val popupWindow = TrayPopupWindow(
                menuFont = menuFont,
                onShow = onRestore,
                onExit = onExit,
            )

            val icon = TrayIcon(scaled, AppVersion.NAME_ZH).apply {
                isImageAutoSize = true
                addMouseListener(
                    object : MouseAdapter() {
                        override fun mouseClicked(e: MouseEvent) {
                            if (e.button == MouseEvent.BUTTON1) {
                                onRestore()
                            }
                        }

                        override fun mousePressed(e: MouseEvent) {
                            if (e.isPopupTrigger || e.button == MouseEvent.BUTTON3) {
                                popupWindow.showNearPointer(e.xOnScreen, e.yOnScreen)
                            }
                        }

                        override fun mouseReleased(e: MouseEvent) {
                            if (e.isPopupTrigger || e.button == MouseEvent.BUTTON3) {
                                popupWindow.showNearPointer(e.xOnScreen, e.yOnScreen)
                            }
                        }
                    }
                )
            }
            try {
                tray.add(icon)
            } catch (t: Throwable) {
                runCatching { popupWindow.isVisible = false }
                runCatching { popupWindow.dispose() }
                throw t
            }
            object : TrayIconHandle {
                override fun dispose() {
                    runOnEdt {
                        runCatching { popupWindow.isVisible = false }
                        runCatching { popupWindow.dispose() }
                        runCatching { SystemTray.getSystemTray().remove(icon) }
                    }
                }
            }
        }
    }

    /**
     * QQ 风格轻巧纤细白卡托盘菜单：纯文字左对齐、极浅灰悬停与细分隔线。
     */
    private class TrayPopupWindow(
        private val menuFont: Font,
        private val onShow: () -> Unit,
        private val onExit: () -> Unit,
    ) : JDialog(null as Window?) {

        private val shadowPad = 6
        private val cardWidth = 128
        private val itemHeight = 30
        private val innerPad = 4
        private val sepHeight = 7
        private val cardHeight = innerPad * 2 + itemHeight * 2 + sepHeight

        private var hoveredIndex = -1

        init {
            isUndecorated = true
            setType(Window.Type.UTILITY)
            isAlwaysOnTop = true
            runCatching { setBackground(Color(0, 0, 0, 0)) }
            val panel = object : JPanel() {
                init {
                    isOpaque = false
                    preferredSize = Dimension(cardWidth + shadowPad * 2, cardHeight + shadowPad * 2)
                }

                override fun paintComponent(g: Graphics) {
                    val g2 = g.create() as Graphics2D
                    try {
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB)
                        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)

                        val x0 = shadowPad.toDouble()
                        val y0 = shadowPad.toDouble()
                        val w = cardWidth.toDouble()
                        val h = cardHeight.toDouble()
                        val arc = 8.0

                        // 极轻外投影
                        val alphas = intArrayOf(8, 5, 2)
                        for (layer in 3 downTo 1) {
                            val pad = layer * 1.1
                            g2.color = Color(0, 0, 0, alphas[layer - 1])
                            g2.fill(RoundRectangle2D.Double(x0 - pad * 0.45, y0 + pad * 0.55, w + pad * 0.9, h + pad * 0.9, arc + pad, arc + pad))
                        }

                        val themeColors = AppThemeStore.currentColors()
                        val cardShape = RoundRectangle2D.Double(x0, y0, w, h, arc, arc)
                        g2.color = Color(themeColors.bgElevatedSolid.toArgb(), true)
                        g2.fill(cardShape)
                        g2.color = Color(themeColors.borderHairline.toArgb(), true)
                        g2.stroke = BasicStroke(1f)
                        g2.draw(cardShape)

                        val rowX = x0 + innerPad
                        val rowW = w - innerPad * 2
                        val showY = y0 + innerPad
                        drawMenuRow(
                            g2 = g2,
                            x = rowX,
                            y = showY,
                            w = rowW,
                            h = itemHeight.toDouble(),
                            label = "显示主界面",
                            hovered = hoveredIndex == 0,
                        )

                        val sepY = showY + itemHeight + sepHeight / 2.0
                        g2.color = Color(themeColors.borderHairline.toArgb(), true)
                        g2.stroke = BasicStroke(1f)
                        g2.draw(Line2D.Double(x0 + 10.0, sepY, x0 + w - 10.0, sepY))

                        val exitY = showY + itemHeight + sepHeight
                        drawMenuRow(
                            g2 = g2,
                            x = rowX,
                            y = exitY,
                            w = rowW,
                            h = itemHeight.toDouble(),
                            label = "退出",
                            hovered = hoveredIndex == 1,
                        )
                    } finally {
                        g2.dispose()
                    }
                }
            }

            panel.addMouseMotionListener(
                object : MouseAdapter() {
                    override fun mouseMoved(e: MouseEvent) {
                        val next = hitTestRow(e.x, e.y)
                        if (next != hoveredIndex) {
                            hoveredIndex = next
                            panel.repaint()
                        }
                    }
                }
            )
            panel.addMouseListener(
                object : MouseAdapter() {
                    override fun mouseExited(e: MouseEvent) {
                        if (hoveredIndex != -1) {
                            hoveredIndex = -1
                            panel.repaint()
                        }
                    }

                    override fun mousePressed(e: MouseEvent) {
                        if (e.button != MouseEvent.BUTTON1) return
                        when (hitTestRow(e.x, e.y)) {
                            0 -> {
                                isVisible = false
                                onShow()
                            }
                            1 -> {
                                isVisible = false
                                onExit()
                            }
                        }
                    }
                }
            )
            contentPane = panel
            pack()
            addWindowFocusListener(
                object : WindowAdapter() {
                    override fun windowLostFocus(e: WindowEvent) {
                        isVisible = false
                    }
                }
            )
            addKeyListener(
                object : KeyAdapter() {
                    override fun keyPressed(e: KeyEvent) {
                        if (e.keyCode == KeyEvent.VK_ESCAPE) {
                            isVisible = false
                        }
                    }
                }
            )
        }

        private fun hitTestRow(x: Int, y: Int): Int {
            val minX = shadowPad + innerPad
            val maxX = shadowPad + cardWidth - innerPad
            if (x !in minX..maxX) return -1
            val firstTop = shadowPad + innerPad
            val firstBottom = firstTop + itemHeight
            if (y in firstTop until firstBottom) return 0
            val secondTop = firstBottom + sepHeight
            val secondBottom = secondTop + itemHeight
            if (y in secondTop until secondBottom) return 1
            return -1
        }

        private fun drawMenuRow(
            g2: Graphics2D,
            x: Double,
            y: Double,
            w: Double,
            h: Double,
            label: String,
            hovered: Boolean,
        ) {
            val themeColors = AppThemeStore.currentColors()
            if (hovered) {
                g2.color = if (themeColors.isDark) {
                    Color(themeColors.hoverNeutral.toArgb(), true)
                } else {
                    Color(0xF0, 0xF0, 0xF3)
                }
                g2.fill(RoundRectangle2D.Double(x, y, w, h, 5.0, 5.0))
            }
            g2.font = menuFont
            g2.color = Color(themeColors.textPrimary.toArgb(), true)
            val fm = g2.fontMetrics
            val textY = (y + (h - fm.height) / 2.0 + fm.ascent).toFloat()
            g2.drawString(label, (x + 12.0).toFloat(), textY)
        }

        fun showNearPointer(fallbackX: Int, fallbackY: Int) {
            val pointer: Point = runCatching { MouseInfo.getPointerInfo()?.location }.getOrNull()
                ?: Point(fallbackX, fallbackY)
            val gc = resolveScreenConfigurationForPoint(pointer) ?: graphicsConfiguration
            val screenBounds = gc.bounds
            val insets = runCatching { Toolkit.getDefaultToolkit().getScreenInsets(gc) }.getOrNull()
            val target = computeTrayPopupLocation(
                pointer = pointer,
                screenBounds = screenBounds,
                insets = insets,
                popupWidth = width,
                popupHeight = height,
                cardWidth = cardWidth,
                shadowPad = shadowPad,
            )
            hoveredIndex = -1
            setLocation(target.x, target.y)
            if (!isVisible) isVisible = true
            toFront()
            requestFocus()
            repaint()
        }
    }

    private fun runOnEdt(block: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) block() else SwingUtilities.invokeLater(block)
    }

    private fun <T> runOnEdtSync(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return block()
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait {
            result = runCatching(block)
        }
        return checkNotNull(result).getOrThrow()
    }

    private fun loadTrayImage(): Image? = runCatching {
        object {}.javaClass.classLoader?.getResourceAsStream("brand/logo-mark-512.png")?.use {
            ImageIO.read(it)
        }
    }.getOrNull()
}

/**
 * 按指针坐标匹配所在的物理屏幕配置，避免多屏副屏点击托盘时菜单被钳位到主屏。
 */
internal fun resolveScreenConfigurationForPoint(
    point: Point,
    configs: List<GraphicsConfiguration> = runCatching {
        GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.map { it.defaultConfiguration }
    }.getOrDefault(emptyList()),
): GraphicsConfiguration? = configs.firstOrNull { it.bounds.contains(point) }

internal fun computeTrayPopupLocation(
    pointer: Point,
    screenBounds: Rectangle,
    insets: Insets?,
    popupWidth: Int,
    popupHeight: Int,
    cardWidth: Int,
    shadowPad: Int,
): Point {
    val minX = screenBounds.x + (insets?.left ?: 0)
    val minY = screenBounds.y + (insets?.top ?: 0)
    val maxX = screenBounds.x + screenBounds.width - (insets?.right ?: 0) - popupWidth
    val maxY = screenBounds.y + screenBounds.height - (insets?.bottom ?: 0) - popupHeight
    val desiredX = pointer.x - cardWidth / 2
    val desiredY = pointer.y - popupHeight + shadowPad - 6
    val clampedX = desiredX.coerceIn(minX, maxOf(minX, maxX))
    val clampedY = desiredY.coerceIn(minY, maxOf(minY, maxY))
    return Point(clampedX, clampedY)
}

/**
 * 按事件源组件与焦点管理器解析 AWT 按键事件所属窗口，供全局快捷键与内嵌浏览器复用。
 */
internal fun resolveEventWindow(
    e: KeyEvent,
    kfm: KeyboardFocusManager = KeyboardFocusManager.getCurrentKeyboardFocusManager(),
): Window? = when (val comp = e.component) {
    is Window -> comp
    null -> null
    else -> SwingUtilities.getWindowAncestor(comp)
} ?: kfm.activeWindow ?: kfm.focusedWindow

/**
 * AWT 窗口级按键分发器：绕过 Compose 节点焦点丢失与中文输入法 IME 字符映射限制，
 * 确保全局「隐藏到托盘」与阅读器窗口快捷键在任意时刻稳定生效。
 */
object AppKeyDispatcher {

    private val windowHandlers = ConcurrentHashMap<Window, (KeyEvent) -> Boolean>()
    private var dispatcher: KeyEventDispatcher? = null
    private var bossKeyHandler: (() -> Unit)? = null

    fun install(onBossKey: () -> Unit) {
        bossKeyHandler = onBossKey
        if (dispatcher != null) return
        val created = KeyEventDispatcher { e ->
            if (e.id != KeyEvent.KEY_PRESSED) return@KeyEventDispatcher false
            val capture = ShortcutStore.captureCallback
            if (capture != null) {
                return@KeyEventDispatcher capture(e)
            }
            if (ShortcutStore.matchAwt(e) == ShortcutAction.BOSS_KEY) {
                bossKeyHandler?.invoke()
                return@KeyEventDispatcher true
            }
            val targetWindow = resolveEventWindow(e)
            val handler = targetWindow?.let { windowHandlers[it] } ?: return@KeyEventDispatcher false
            handler(e)
        }
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(created)
        dispatcher = created
    }

    fun uninstall() {
        val current = dispatcher ?: return
        dispatcher = null
        bossKeyHandler = null
        windowHandlers.clear()
        KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(current)
    }

    fun registerWindowHandler(window: Window, handler: (KeyEvent) -> Boolean) {
        windowHandlers[window] = handler
    }

    fun unregisterWindowHandler(window: Window) {
        windowHandlers.remove(window)
    }
}
