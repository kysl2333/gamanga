package app.gamanga.desktop.core

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BossKeyTrayTest {

    private class FakeTrayHandle(
        private val onDispose: () -> Unit = {},
    ) : TrayIconHandle {
        var disposedCount = 0
            private set

        override fun dispose() {
            disposedCount++
            onDispose()
        }
    }

    private class FakeSystemTrayAdapter(
        var supported: Boolean = true,
        var failAdd: Boolean = false,
    ) : SystemTrayAdapter {
        var addCalls = 0
            private set
        var partialCleanupCount = 0
            private set
        val handles = mutableListOf<FakeTrayHandle>()
        var lastOnRestore: (() -> Unit)? = null
            private set
        var lastOnExit: (() -> Unit)? = null
            private set

        override fun isSupported(): Boolean = supported

        override fun addIcon(onRestore: () -> Unit, onExit: () -> Unit): TrayIconHandle {
            addCalls++
            if (failAdd) {
                partialCleanupCount++
                throw IllegalStateException("tray registration failed")
            }
            lastOnRestore = onRestore
            lastOnExit = onExit
            return FakeTrayHandle().also { handles += it }
        }
    }

    @AfterTest
    fun tearDown() {
        BossKeyTray.resetForTest()
    }

    @Test
    fun `unsupported tray keeps window visible and returns false`() {
        val fake = FakeSystemTrayAdapter(supported = false)
        BossKeyTray.resetForTest(fake)

        assertFalse(BossKeyTray.canUseTray())
        assertFalse(BossKeyTray.hide())
        assertFalse(BossKeyTray.hidden)
        assertEquals(0, fake.addCalls)
    }

    @Test
    fun `tray registration failure cleans up partial state keeps window visible and returns false`() {
        val fake = FakeSystemTrayAdapter(supported = true, failAdd = true)
        BossKeyTray.resetForTest(fake)

        assertTrue(BossKeyTray.canUseTray())
        assertFalse(BossKeyTray.hide())
        assertFalse(BossKeyTray.hidden)
        assertEquals(1, fake.addCalls)
        assertEquals(1, fake.partialCleanupCount)
        assertTrue(fake.handles.isEmpty())
    }

    @Test
    fun `successful registration hides window and restore resets hidden state`() {
        val fake = FakeSystemTrayAdapter(supported = true, failAdd = false)
        BossKeyTray.resetForTest(fake)

        assertTrue(BossKeyTray.hide())
        assertTrue(BossKeyTray.hidden)
        assertEquals(1, fake.addCalls)
        assertEquals(1, fake.handles.size)
        assertEquals(0, fake.handles.first().disposedCount)

        // 触发托盘恢复回调：未开启常驻托盘时应恢复可见并释放托盘图标
        fake.lastOnRestore?.invoke()
        assertFalse(BossKeyTray.hidden)
        assertEquals(1, fake.handles.first().disposedCount)
    }

    @Test
    fun `existing tray icon is reused across trayEnabled hide and restore cycles`() {
        val fake = FakeSystemTrayAdapter(supported = true, failAdd = false)
        BossKeyTray.resetForTest(fake)

        BossKeyTray.setTrayEnabled(true)
        assertEquals(1, fake.addCalls)
        assertFalse(BossKeyTray.hidden)

        // 已注册托盘图标时，隐藏与恢复循环必须复用现有图标而非重复注册
        assertTrue(BossKeyTray.hide())
        assertTrue(BossKeyTray.hidden)
        assertEquals(1, fake.addCalls)
        assertEquals(0, fake.handles.first().disposedCount)

        BossKeyTray.restore()
        assertFalse(BossKeyTray.hidden)
        assertEquals(0, fake.handles.first().disposedCount)

        assertTrue(BossKeyTray.hide())
        assertTrue(BossKeyTray.hidden)
        assertEquals(1, fake.addCalls)

        BossKeyTray.dispose()
        assertEquals(1, fake.handles.first().disposedCount)
    }
}
