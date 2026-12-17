package app.gamanga.desktop.ui

import app.gamanga.desktop.core.resolveEventWindow
import java.awt.Canvas
import java.awt.Window
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.JFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowserKeyRouterTest {

    private val dummyComponent = Canvas()

    private fun keyEvent(
        id: Int,
        keyCode: Int,
        keyChar: Char = KeyEvent.CHAR_UNDEFINED,
        modifiers: Int = 0,
        source: java.awt.Component = dummyComponent,
    ): KeyEvent = KeyEvent(source, id, System.currentTimeMillis(), modifiers, keyCode, keyChar)

    @Test
    fun `forwards keys only for active host window with canvas focus and single-delivers printable text`() {
        val hostWindow = JFrame("Host")
        val otherWindow = JFrame("Other")
        try {
            var currentEventWindow: Window? = hostWindow
            var hostActive = true
            val forwarded = mutableListOf<KeyEvent>()

            val router = BrowserKeyRouter(
                hostWindow = hostWindow,
                resolveWindow = { currentEventWindow },
                isHostWindowActive = { hostActive },
                isShortcutCaptureActive = { false },
                isBossKeyEvent = { false },
                onForwardKey = { forwarded += it },
            )

            // 初始未获得画布焦点时不转发
            assertFalse(router.dispatch(keyEvent(KeyEvent.KEY_TYPED, KeyEvent.VK_UNDEFINED, 'a')))
            assertEquals(0, forwarded.size)

            // 画布聚焦后：可打印字符仅 KEY_TYPED 转发一次，KEY_PRESSED/RELEASED 不重复转发
            router.onCanvasFocusChanged(true)
            assertFalse(router.dispatch(keyEvent(KeyEvent.KEY_PRESSED, KeyEvent.VK_A, 'a')))
            assertTrue(router.dispatch(keyEvent(KeyEvent.KEY_TYPED, KeyEvent.VK_UNDEFINED, 'a')))
            assertFalse(router.dispatch(keyEvent(KeyEvent.KEY_RELEASED, KeyEvent.VK_A, 'a')))
            assertEquals(1, forwarded.size)
            assertEquals(KeyEvent.KEY_TYPED, forwarded.single().id)

            // 控制键与带命令修饰键的组合仍走 KEY_PRESSED
            assertTrue(router.dispatch(keyEvent(KeyEvent.KEY_PRESSED, KeyEvent.VK_ENTER, '\n')))
            assertTrue(
                router.dispatch(
                    keyEvent(KeyEvent.KEY_PRESSED, KeyEvent.VK_C, 'c', InputEvent.CTRL_DOWN_MASK)
                )
            )
            assertEquals(3, forwarded.size)

            // 切到其他窗口：0 转发
            currentEventWindow = otherWindow
            assertFalse(router.dispatch(keyEvent(KeyEvent.KEY_TYPED, KeyEvent.VK_UNDEFINED, 'b')))
            assertEquals(3, forwarded.size)

            // 宿主窗口非激活态：0 转发
            currentEventWindow = hostWindow
            hostActive = false
            assertFalse(router.dispatch(keyEvent(KeyEvent.KEY_TYPED, KeyEvent.VK_UNDEFINED, 'c')))
            assertEquals(3, forwarded.size)
        } finally {
            hostWindow.dispose()
            otherWindow.dispose()
        }
    }

    @Test
    fun `address bar focus, ime process key, boss key, shortcut capture, blur and dispose yield keyboard`() {
        val hostWindow = JFrame("Host")
        try {
            var captureActive = false
            var bossKey = false
            val forwarded = mutableListOf<KeyEvent>()

            val router = BrowserKeyRouter(
                hostWindow = hostWindow,
                resolveWindow = { hostWindow },
                isHostWindowActive = { true },
                isShortcutCaptureActive = { captureActive },
                isBossKeyEvent = { bossKey },
                onForwardKey = { forwarded += it },
            )
            router.onPagePress()

            // 地址栏聚焦让路
            router.onAddressBarFocusChanged(true)
            assertFalse(router.dispatch(keyEvent(KeyEvent.KEY_TYPED, KeyEvent.VK_UNDEFINED, 'x')))
            assertEquals(0, forwarded.size)

            // 点回画布恢复
            router.onPagePress()
            assertTrue(router.dispatch(keyEvent(KeyEvent.KEY_TYPED, KeyEvent.VK_UNDEFINED, 'x')))
            assertEquals(1, forwarded.size)

            // IME VK_PROCESSKEY 放行
            assertFalse(router.dispatch(keyEvent(KeyEvent.KEY_PRESSED, BrowserKeyRouter.VK_PROCESSKEY)))
            assertEquals(1, forwarded.size)

            // 快捷键录制优先
            captureActive = true
            assertFalse(router.dispatch(keyEvent(KeyEvent.KEY_PRESSED, KeyEvent.VK_F1)))
            captureActive = false

            // 老板键优先
            bossKey = true
            assertFalse(router.dispatch(keyEvent(KeyEvent.KEY_PRESSED, KeyEvent.VK_H, 'h', InputEvent.ALT_DOWN_MASK)))
            bossKey = false
            assertEquals(1, forwarded.size)

            // 宿主窗口失焦立即释放键盘归属
            router.onHostWindowDeactivated()
            assertFalse(router.pageHasKeys)
            assertFalse(router.canvasHasFocus)
            assertFalse(router.dispatch(keyEvent(KeyEvent.KEY_TYPED, KeyEvent.VK_UNDEFINED, 'y')))
            assertEquals(1, forwarded.size)

            // 重新点回画布后再 dispose，永久停止转发
            router.onPagePress()
            router.onDispose()
            assertFalse(router.overlayActive)
            assertFalse(router.dispatch(keyEvent(KeyEvent.KEY_TYPED, KeyEvent.VK_UNDEFINED, 'z')))
            assertEquals(1, forwarded.size)
        } finally {
            hostWindow.dispose()
        }
    }

    @Test
    fun `resolveEventWindow returns direct window component`() {
        val window = JFrame("Direct")
        try {
            val event = keyEvent(KeyEvent.KEY_PRESSED, KeyEvent.VK_ESCAPE, source = window)
            assertTrue(resolveEventWindow(event) === window)
        } finally {
            window.dispose()
        }
    }
}
