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

    @Test
    fun `BrowserImeDeduplicator suppresses cross-channel duplicate commit while preserving repeated chars`() {
        var now = 1000L
        val dedup = BrowserImeDeduplicator(windowMs = 150L, nowMs = { now })

        // IME 上屏先到，AWT KEY_TYPED 后到：只放行一次
        assertTrue(dedup.shouldForward(BrowserTextChannel.IME_COMMIT, '你'))
        assertTrue(dedup.shouldForward(BrowserTextChannel.IME_COMMIT, '好'))
        now += 10L
        assertFalse(dedup.shouldForward(BrowserTextChannel.AWT_KEY_TYPED, '你'))
        assertFalse(dedup.shouldForward(BrowserTextChannel.AWT_KEY_TYPED, '好'))

        // 连续输入相同字符「哈哈」：两遍合法放行，另一通道的两遍全部拦截
        now += 200L
        assertTrue(dedup.shouldForward(BrowserTextChannel.IME_COMMIT, '哈'))
        assertTrue(dedup.shouldForward(BrowserTextChannel.IME_COMMIT, '哈'))
        now += 5L
        assertFalse(dedup.shouldForward(BrowserTextChannel.AWT_KEY_TYPED, '哈'))
        assertFalse(dedup.shouldForward(BrowserTextChannel.AWT_KEY_TYPED, '哈'))

        // 超过时间窗口后同一字符可再次正常输入
        now += 200L
        assertTrue(dedup.shouldForward(BrowserTextChannel.AWT_KEY_TYPED, '哈'))

        // clear() 清空后另一通道立即放行
        dedup.clear()
        assertTrue(dedup.shouldForward(BrowserTextChannel.IME_COMMIT, '哈'))

        // 超过队列上限 64 后最早记录被淘汰
        dedup.clear()
        assertTrue(dedup.shouldForward(BrowserTextChannel.IME_COMMIT, '!'))
        repeat(64) {
            assertTrue(dedup.shouldForward(BrowserTextChannel.IME_COMMIT, 'a'))
        }
        assertTrue(dedup.shouldForward(BrowserTextChannel.AWT_KEY_TYPED, '!'))
    }

    @Test
    fun `BrowserKeyRouter yields all keys while IME is actively composing`() {
        val hostWindow = JFrame("Host")
        try {
            var composing = true
            val forwarded = mutableListOf<KeyEvent>()
            val router = BrowserKeyRouter(
                hostWindow = hostWindow,
                resolveWindow = { hostWindow },
                isHostWindowActive = { true },
                isShortcutCaptureActive = { false },
                isBossKeyEvent = { false },
                isImeComposing = { composing },
                onForwardKey = { forwarded += it },
            )
            router.onPagePress()

            assertFalse(router.dispatch(keyEvent(KeyEvent.KEY_PRESSED, KeyEvent.VK_BACK_SPACE)))
            assertTrue(router.dispatch(keyEvent(KeyEvent.KEY_TYPED, KeyEvent.VK_UNDEFINED, 'n')))
            assertEquals(0, forwarded.size)

            composing = false
            assertTrue(router.dispatch(keyEvent(KeyEvent.KEY_PRESSED, KeyEvent.VK_BACK_SPACE)))
            assertEquals(1, forwarded.size)
        } finally {
            hostWindow.dispose()
        }
    }

    @Test
    fun `BrowserImeDeduplicator enforces 450ms cross-channel window and drops rapid duplicate commits`() {
        var now = 1_000L
        val dedup = BrowserImeDeduplicator(nowMs = { now })

        // 450ms 窗口内跨通道同一字符只放行一次
        assertTrue(dedup.shouldForward(BrowserTextChannel.IME_COMMIT, '汉'))
        now += 400L
        assertFalse(dedup.shouldForward(BrowserTextChannel.AWT_KEY_TYPED, '汉'))

        // 超过 450ms 允许再次输入
        now += 500L
        assertTrue(dedup.shouldForward(BrowserTextChannel.IME_COMMIT, '字'))
        now += 460L
        assertTrue(dedup.shouldForward(BrowserTextChannel.AWT_KEY_TYPED, '字'))

        // 90ms 内重复多字词串回放被拦截，正常叠字连打单字仍放行
        assertTrue(dedup.shouldForwardCommit("你好"))
        now += 50L
        assertFalse(dedup.shouldForwardCommit("你好"))
        now += 100L
        assertTrue(dedup.shouldForwardCommit("你好"))
        assertTrue(dedup.shouldForwardCommit("哈"))
        assertTrue(dedup.shouldForwardCommit("哈"))
    }

    @Test
    fun `diffCommittedImeText isolates incremental text before async clear completes`() {
        assertEquals("你好", diffCommittedImeText("", "你好"))
        assertEquals("世界", diffCommittedImeText("你好", "你好世界"))
        assertEquals("", diffCommittedImeText("你好", "你"))
        assertEquals("", diffCommittedImeText("你好", ""))
        assertEquals("新词", diffCommittedImeText("你好", "新词"))
    }
}
