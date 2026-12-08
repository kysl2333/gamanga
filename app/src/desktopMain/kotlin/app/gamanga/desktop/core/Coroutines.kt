package app.gamanga.desktop.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/**
 * 协程安全的 runCatching：遇到 [CancellationException] 强制重抛，防止僵尸协程继续写入 UI 状态。
 */
internal inline fun <T> suspendRunCatching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Result.failure(t)
    }

/**
 * 允许将 `withTimeout` 抛出的 [TimeoutCancellationException] 视作普通失败的协程安全封装，
 * 但外部作用域取消仍立即重抛。
 */
internal inline fun <T> suspendRunCatchingAllowTimeout(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: TimeoutCancellationException) {
        Result.failure(e)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Result.failure(t)
    }
