package app.gamanga.desktop.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.gamanga.desktop.model.ShortcutAction
import app.gamanga.desktop.model.ShortcutStore
import java.awt.Image
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.Window
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import javax.swing.SwingUtilities

/**
 * 系统托盘与窗口隐藏控制器：隐藏主窗口与所有独立阅读器窗口至系统托盘，支持左键点击或菜单恢复/退出。
 */
object BossKeyTray {

    var hidden by mutableStateOf(false)
        private set

    @Volatile
    var closeToTray: Boolean = false

    private var trayIcon: TrayIcon? = null
    private var exitHandler: (() -> Unit)? = null
    private var restoreHandler: (() -> Unit)? = null

    fun installExitHandler(onExit: () -> Unit) {
        exitHandler = onExit
    }

    fun canUseTray(): Boolean = runCatching { SystemTray.isSupported() }.getOrDefault(false)

    fun hide(onRestore: () -> Unit = {}): Boolean {
        if (!canUseTray()) return false
        restoreHandler = onRestore
        if (!hidden) {
            hidden = true
            ensureTrayIcon()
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
        if (!hidden) return
        hidden = false
        removeTrayIcon()
        restoreHandler?.invoke()
    }

    fun dispose() {
        hidden = false
        removeTrayIcon()
        exitHandler = null
        restoreHandler = null
    }

    private fun ensureTrayIcon() {
        if (runCatching { !SystemTray.isSupported() }.getOrDefault(true)) return
        runOnEdt {
            if (trayIcon != null || !hidden) return@runOnEdt
            runCatching {
                val tray = SystemTray.getSystemTray()
                val rawImg = loadTrayImage() ?: BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
                val size = tray.trayIconSize
                val scaled = rawImg.getScaledInstance(size.width.coerceAtLeast(16), size.height.coerceAtLeast(16), Image.SCALE_SMOOTH)
                val menu = PopupMenu()
                val showItem = MenuItem("恢复窗口").apply {
                    addActionListener { restore() }
                }
                val exitItem = MenuItem("退出应用").apply {
                    addActionListener {
                        dispose()
                        exitHandler?.invoke()
                    }
                }
                menu.add(showItem)
                menu.addSeparator()
                menu.add(exitItem)
                val icon = TrayIcon(scaled, AppVersion.TITLE, menu).apply {
                    isImageAutoSize = true
                    addMouseListener(
                        object : MouseAdapter() {
                            override fun mouseClicked(e: MouseEvent) {
                                if (e.button == MouseEvent.BUTTON1) restore()
                            }
                        }
                    )
                }
                tray.add(icon)
                trayIcon = icon
            }.onFailure { AppLog.w("BossKeyTray", "add tray icon failed", it) }
        }
    }

    private fun removeTrayIcon() {
        val current = trayIcon ?: return
        trayIcon = null
        runOnEdt {
            runCatching { SystemTray.getSystemTray().remove(current) }
        }
    }

    private fun runOnEdt(block: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) block() else SwingUtilities.invokeLater(block)
    }

    private fun loadTrayImage(): Image? = runCatching {
        object {}.javaClass.classLoader?.getResourceAsStream("brand/logo-mark-512.png")?.use {
            ImageIO.read(it)
        }
    }.getOrNull()
}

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
            val targetWindow = (e.component?.let { SwingUtilities.getWindowAncestor(it) })
                ?: KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
                ?: KeyboardFocusManager.getCurrentKeyboardFocusManager().focusedWindow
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
