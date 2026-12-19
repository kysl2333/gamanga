package app.gamanga.desktop.core.webview

/**
 * JCEF 宿主异步关闭生命周期状态机。
 *
 * CONSTRAINT: JCEF 的 `browser.close(true)` 是异步的，底层 `CefClient` 原生对象必须在
 * `CefLifeSpanHandler.onBeforeClose` 回调之后再释放；若在 `close(true)` 后同步调用
 * `client.dispose()` 或在 `onAfterCreated` 之前销毁，会在 `N_DoMessageLoopWork` 中触发
 * `libcef.dll` 原生崩溃。
 */
internal class JcefHostLifecycle {

    enum class CreatedAction {
        /** 正常完成创建，可继续初始化焦点、挂起导航与视口。 */
        INITIALIZE,
        /** 创建完成前已请求关闭，应立即补发 `browser.close(true)`。 */
        CLOSE_BROWSER_NOW,
        /** 重复回调（如同一 client 的弹窗）或已释放，忽略。 */
        IGNORE,
    }

    enum class CloseAction {
        /** 已创建，应发 `browser.close(true)` 并安排兜底超时。 */
        CLOSE_BROWSER_AND_SCHEDULE_FALLBACK,
        /** 尚未完成 `onAfterCreated`，等待创建回调补发关闭并安排兜底超时。 */
        DEFER_UNTIL_CREATED_AND_SCHEDULE_FALLBACK,
        /** 重复关闭，幂等忽略。 */
        NO_OP,
    }

    enum class BeforeCloseAction {
        /** 首次收到关闭完成通知，应推迟到下一轮 EDT 释放 `CefClient` 与离屏画布。 */
        DISPOSE_CLIENT_AND_CANVAS,
        /** 已释放过，幂等忽略。 */
        NO_OP,
    }

    enum class TimeoutAction {
        /** 超时前尚未发过关闭，先尝试关闭浏览器再释放资源。 */
        CLOSE_BROWSER_AND_DISPOSE,
        /** 超时前已发过关闭但未等到 `onBeforeClose`，直接释放资源防泄漏。 */
        DISPOSE_ONLY,
        /** 已在超时前正常释放，忽略。 */
        NO_OP,
    }

    private val lock = Any()

    @Volatile
    private var created = false

    @Volatile
    private var closeRequested = false

    private var browserCloseSent = false

    @Volatile
    private var disposed = false

    val isCreated: Boolean get() = created
    val isClosed: Boolean get() = closeRequested || disposed
    val isDisposed: Boolean get() = disposed

    fun onAfterCreated(): CreatedAction = synchronized(lock) {
        if (created || disposed) return CreatedAction.IGNORE
        created = true
        if (closeRequested) {
            if (!browserCloseSent) {
                browserCloseSent = true
                return CreatedAction.CLOSE_BROWSER_NOW
            }
            return CreatedAction.IGNORE
        }
        CreatedAction.INITIALIZE
    }

    fun requestClose(): CloseAction = synchronized(lock) {
        if (closeRequested || disposed) return CloseAction.NO_OP
        closeRequested = true
        if (created && !browserCloseSent) {
            browserCloseSent = true
            CloseAction.CLOSE_BROWSER_AND_SCHEDULE_FALLBACK
        } else {
            CloseAction.DEFER_UNTIL_CREATED_AND_SCHEDULE_FALLBACK
        }
    }

    fun onBeforeClose(): BeforeCloseAction = synchronized(lock) {
        if (disposed) return BeforeCloseAction.NO_OP
        disposed = true
        closeRequested = true
        browserCloseSent = true
        BeforeCloseAction.DISPOSE_CLIENT_AND_CANVAS
    }

    fun onFallbackTimeout(): TimeoutAction = synchronized(lock) {
        if (disposed) return TimeoutAction.NO_OP
        disposed = true
        closeRequested = true
        if (!browserCloseSent) {
            browserCloseSent = true
            TimeoutAction.CLOSE_BROWSER_AND_DISPOSE
        } else {
            TimeoutAction.DISPOSE_ONLY
        }
    }
}
