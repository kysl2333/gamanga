package app.gamanga.desktop.core.webview

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JcefHostLifecycleTest {

    @Test
    fun `normal lifecycle initializes then closes asynchronously and disposes onBeforeClose`() {
        val lc = JcefHostLifecycle()
        assertFalse(lc.isCreated)
        assertFalse(lc.isClosed)
        assertFalse(lc.isDisposed)

        assertEquals(JcefHostLifecycle.CreatedAction.INITIALIZE, lc.onAfterCreated())
        assertTrue(lc.isCreated)
        assertFalse(lc.isClosed)

        // 同一 client 的重复 onAfterCreated（如弹窗）应忽略
        assertEquals(JcefHostLifecycle.CreatedAction.IGNORE, lc.onAfterCreated())

        assertEquals(
            JcefHostLifecycle.CloseAction.CLOSE_BROWSER_AND_SCHEDULE_FALLBACK,
            lc.requestClose(),
        )
        assertTrue(lc.isClosed)
        assertFalse(lc.isDisposed)

        // 重复 close 幂等
        assertEquals(JcefHostLifecycle.CloseAction.NO_OP, lc.requestClose())

        // onBeforeClose 到达后释放 client 与 canvas
        assertEquals(
            JcefHostLifecycle.BeforeCloseAction.DISPOSE_CLIENT_AND_CANVAS,
            lc.onBeforeClose(),
        )
        assertTrue(lc.isDisposed)

        // 后续重复回调与兜底超时均应忽略
        assertEquals(JcefHostLifecycle.BeforeCloseAction.NO_OP, lc.onBeforeClose())
        assertEquals(JcefHostLifecycle.TimeoutAction.NO_OP, lc.onFallbackTimeout())
    }

    @Test
    fun `close before onAfterCreated defers browser close until created arrives`() {
        val lc = JcefHostLifecycle()

        assertEquals(
            JcefHostLifecycle.CloseAction.DEFER_UNTIL_CREATED_AND_SCHEDULE_FALLBACK,
            lc.requestClose(),
        )
        assertTrue(lc.isClosed)
        assertFalse(lc.isCreated)
        assertFalse(lc.isDisposed)

        // onAfterCreated 到达后不再初始化，而是立即补发 browser.close(true)
        assertEquals(JcefHostLifecycle.CreatedAction.CLOSE_BROWSER_NOW, lc.onAfterCreated())
        assertTrue(lc.isCreated)
        assertFalse(lc.isDisposed)

        // 最终在 onBeforeClose 释放 client 与 canvas
        assertEquals(
            JcefHostLifecycle.BeforeCloseAction.DISPOSE_CLIENT_AND_CANVAS,
            lc.onBeforeClose(),
        )
        assertTrue(lc.isDisposed)
    }

    @Test
    fun `fallback timeout closes and disposes when onAfterCreated never arrives`() {
        val lc = JcefHostLifecycle()

        assertEquals(
            JcefHostLifecycle.CloseAction.DEFER_UNTIL_CREATED_AND_SCHEDULE_FALLBACK,
            lc.requestClose(),
        )
        assertEquals(
            JcefHostLifecycle.TimeoutAction.CLOSE_BROWSER_AND_DISPOSE,
            lc.onFallbackTimeout(),
        )
        assertTrue(lc.isDisposed)

        // 迟到的 onAfterCreated / onBeforeClose 均被忽略
        assertEquals(JcefHostLifecycle.CreatedAction.IGNORE, lc.onAfterCreated())
        assertEquals(JcefHostLifecycle.BeforeCloseAction.NO_OP, lc.onBeforeClose())
    }

    @Test
    fun `fallback timeout disposes only when browser close was already sent`() {
        val lc = JcefHostLifecycle()
        assertEquals(JcefHostLifecycle.CreatedAction.INITIALIZE, lc.onAfterCreated())
        assertEquals(
            JcefHostLifecycle.CloseAction.CLOSE_BROWSER_AND_SCHEDULE_FALLBACK,
            lc.requestClose(),
        )

        // onBeforeClose 未按时到达时，超时仅释放 client/canvas
        assertEquals(JcefHostLifecycle.TimeoutAction.DISPOSE_ONLY, lc.onFallbackTimeout())
        assertTrue(lc.isDisposed)
        assertEquals(JcefHostLifecycle.BeforeCloseAction.NO_OP, lc.onBeforeClose())
    }
}
