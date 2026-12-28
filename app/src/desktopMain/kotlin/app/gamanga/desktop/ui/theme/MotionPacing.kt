package app.gamanga.desktop.ui.theme

import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.Frame
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.ContinuationInterceptor
import kotlin.math.abs

// CONSTRAINT: 桌面端 Compose 无脏区局部重绘，所有并发微动效必须对齐到单一按需帧时钟并原子提交快照；
// 前台可见活跃 16ms (~60 FPS) 对齐 60Hz / Win10 15.6ms 时钟避免跳拍掉帧，后台失焦自动降频至 67ms (~15 FPS)，
// 全部窗口最小化或托盘隐藏时彻底挂起协程（0% CPU / 0% GPU），切回前台即时唤醒。
internal const val PACED_ANIMATION_FRAME_MS = 16L
internal const val PACED_BACKGROUND_FRAME_MS = 67L

private enum class WindowPacingMode {
    FOCUSED,
    UNFOCUSED,
    PAUSED,
}

/**
 * 进程级按需动效合拍时钟：
 * - 所有活跃微动效（开关、悬停、按压、封面浮影、波浪等）在同一节拍内批量计算并原子提交单个 Compose Snapshot，
 *   彻底消除多协程独立 `delay` 相位错开导致的成倍整窗重绘；
 * - 绑定 AWT 窗口焦点/最小化/可见态：后台自动降频、全部隐藏或最小化时挂起等待唤醒信号；
 * - 全部动画收敛或注销后时钟协程立即退出，静默态 0% CPU / 0% GPU。
 */
internal object MotionPacingClock {
    private class DriverEntry(
        val uiScope: CoroutineScope,
        val dispatcherKey: Any,
        val onTick: (Long) -> Boolean,
    )

    private class DispatcherRunner(
        val wakeupSignal: Channel<Unit> = Channel(Channel.CONFLATED),
        var running: Boolean = false,
    )

    private val stateLock = Any()
    private val activeDrivers = ConcurrentHashMap<Any, DriverEntry>()
    private val runners = HashMap<Any, DispatcherRunner>()
    private val trackedWindows = CopyOnWriteArrayList<Window>()
    @Volatile
    private var pacingMode: WindowPacingMode = WindowPacingMode.FOCUSED

    fun registerWindow(window: Window) {
        if (!trackedWindows.contains(window)) {
            trackedWindows.add(window)
        }
        recomputeWindowPacing()
    }

    fun unregisterWindow(window: Window) {
        trackedWindows.remove(window)
        recomputeWindowPacing()
    }

    fun recomputeWindowPacing() {
        val next = computeWindowPacingMode()
        synchronized(stateLock) {
            val prev = pacingMode
            pacingMode = next
            if (next != prev && (prev == WindowPacingMode.PAUSED || next == WindowPacingMode.FOCUSED)) {
                for (runner in runners.values) {
                    runner.wakeupSignal.trySend(Unit)
                }
            }
        }
    }

    private fun isWindowOrOwnedFocused(w: Window, depth: Int = 0): Boolean {
        if (runCatching { w.isFocused || w.isActive }.getOrDefault(false)) return true
        if (depth >= 4) return false
        return runCatching {
            w.ownedWindows.any { owned ->
                owned.isShowing && isWindowOrOwnedFocused(owned, depth + 1)
            }
        }.getOrDefault(false)
    }

    private fun computeWindowPacingMode(): WindowPacingMode {
        if (trackedWindows.isEmpty()) return WindowPacingMode.FOCUSED
        var anyVisible = false
        for (w in trackedWindows) {
            val showing = runCatching {
                w.isShowing && (w !is Frame || (w.extendedState and Frame.ICONIFIED) == 0)
            }.getOrDefault(false)
            if (!showing) continue
            anyVisible = true
            if (isWindowOrOwnedFocused(w)) return WindowPacingMode.FOCUSED
        }
        return if (anyVisible) WindowPacingMode.UNFOCUSED else WindowPacingMode.PAUSED
    }

    fun register(key: Any, uiScope: CoroutineScope, onTick: (nowNanos: Long) -> Boolean) {
        if (!uiScope.isActive) return
        // 非聚焦态下触发新动效时即时复核焦点态，避免无边框透明窗漏发事件后卡在 67ms 后台降频，同时避免前台热路径重复查询 AWT。
        if (pacingMode != WindowPacingMode.FOCUSED) recomputeWindowPacing()
        val dispatcherKey: Any = uiScope.coroutineContext[ContinuationInterceptor] ?: uiScope
        activeDrivers[key] = DriverEntry(uiScope, dispatcherKey, onTick)
        ensureRunning(dispatcherKey, uiScope)
    }

    fun unregister(key: Any) {
        val removed = activeDrivers.remove(key) ?: return
        val dispatcherKey = removed.dispatcherKey
        if (findActiveScopeFor(dispatcherKey) == null) {
            synchronized(stateLock) {
                if (findActiveScopeFor(dispatcherKey) == null) {
                    runners[dispatcherKey]?.wakeupSignal?.trySend(Unit)
                }
            }
        }
    }

    private fun findActiveScopeFor(dispatcherKey: Any): CoroutineScope? {
        for ((key, entry) in activeDrivers.entries) {
            if (!entry.uiScope.isActive) {
                activeDrivers.remove(key, entry)
                continue
            }
            if (entry.dispatcherKey == dispatcherKey) return entry.uiScope
        }
        return null
    }

    private fun tryReleaseRunner(dispatcherKey: Any, runner: DispatcherRunner): Boolean {
        synchronized(stateLock) {
            if (runners[dispatcherKey] !== runner) return true
            if (findActiveScopeFor(dispatcherKey) == null) {
                runner.running = false
                runners.remove(dispatcherKey)
                return true
            }
            return false
        }
    }

    // CONSTRAINT: 节拍循环直接挂载到 Compose UI 线程对应的 CoroutineScope，
    // 确保 Snapshot.withMutableSnapshot 与 SnapshotStateObserver 通知始终在 UI 线程执行；
    // 生产环境所有窗口共享单一 SwingDispatcher，按 dispatcherKey 合并为唯一节拍协程，
    // 经 stateLock 串行化启停与释放，静默态自动退出并清理条目（0% CPU/GPU、零泄漏）。
    private fun ensureRunning(dispatcherKey: Any, runnerScope: CoroutineScope) {
        if (!runnerScope.isActive) return
        val runner: DispatcherRunner
        synchronized(stateLock) {
            val existing = runners[dispatcherKey]
            if (existing != null && existing.running) return
            runner = existing ?: DispatcherRunner().also { runners[dispatcherKey] = it }
            runner.running = true
        }
        launchRunner(dispatcherKey, runner, runnerScope)
    }

    private fun launchRunner(
        dispatcherKey: Any,
        runner: DispatcherRunner,
        runnerScope: CoroutineScope,
    ) {
        try {
            runnerScope.launch {
                var released = false
                try {
                    while (isActive) {
                        if (tryReleaseRunner(dispatcherKey, runner)) {
                            released = true
                            break
                        }
                        when (pacingMode) {
                            WindowPacingMode.PAUSED -> {
                                runner.wakeupSignal.receive()
                                continue
                            }
                            WindowPacingMode.UNFOCUSED -> {
                                withTimeoutOrNull(PACED_BACKGROUND_FRAME_MS) {
                                    runner.wakeupSignal.receive()
                                }
                            }
                            WindowPacingMode.FOCUSED -> {
                                delay(PACED_ANIMATION_FRAME_MS)
                            }
                        }
                        if (tryReleaseRunner(dispatcherKey, runner)) {
                            released = true
                            break
                        }
                        if (pacingMode == WindowPacingMode.PAUSED) continue
                        val tickNow = System.nanoTime()
                        try {
                            Snapshot.withMutableSnapshot {
                                val iter = activeDrivers.entries.iterator()
                                while (iter.hasNext()) {
                                    val entry = iter.next()
                                    val driver = entry.value
                                    if (driver.dispatcherKey != dispatcherKey) continue
                                    if (!driver.uiScope.isActive) {
                                        activeDrivers.remove(entry.key, driver)
                                        continue
                                    }
                                    val keepGoing = try {
                                        driver.onTick(tickNow)
                                    } catch (_: Throwable) {
                                        false
                                    }
                                    if (!keepGoing) {
                                        activeDrivers.remove(entry.key, driver)
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            // 快照并发冲突时跳过本拍，下一拍继续收敛
                        }
                    }
                } finally {
                    if (!released) {
                        var nextScope: CoroutineScope? = null
                        synchronized(stateLock) {
                            if (runners[dispatcherKey] === runner) {
                                nextScope = findActiveScopeFor(dispatcherKey)
                                if (nextScope == null) {
                                    runner.running = false
                                    runners.remove(dispatcherKey)
                                }
                            }
                        }
                        val handoff = nextScope
                        if (handoff != null) {
                            launchRunner(dispatcherKey, runner, handoff)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            synchronized(stateLock) {
                if (runners[dispatcherKey] === runner) {
                    runner.running = false
                    runners.remove(dispatcherKey)
                }
            }
        }
    }
}

/**
 * 将桌面窗口的焦点、最小化与显隐生命周期绑定到 [MotionPacingClock]，
 * 实现后台自动降频与全部最小化/隐藏时 0% CPU/GPU 挂起。
 */
@Composable
fun BindMotionPacingWindow(window: Window) {
    DisposableEffect(window) {
        val windowListener = object : WindowAdapter() {
            override fun windowActivated(e: WindowEvent?) = MotionPacingClock.recomputeWindowPacing()
            override fun windowDeactivated(e: WindowEvent?) = MotionPacingClock.recomputeWindowPacing()
            override fun windowGainedFocus(e: WindowEvent?) = MotionPacingClock.recomputeWindowPacing()
            override fun windowLostFocus(e: WindowEvent?) = MotionPacingClock.recomputeWindowPacing()
            override fun windowIconified(e: WindowEvent?) = MotionPacingClock.recomputeWindowPacing()
            override fun windowDeiconified(e: WindowEvent?) = MotionPacingClock.recomputeWindowPacing()
            override fun windowOpened(e: WindowEvent?) = MotionPacingClock.recomputeWindowPacing()
            override fun windowClosed(e: WindowEvent?) = MotionPacingClock.recomputeWindowPacing()
            override fun windowStateChanged(e: WindowEvent?) = MotionPacingClock.recomputeWindowPacing()
        }
        val componentListener = object : ComponentAdapter() {
            override fun componentShown(e: ComponentEvent?) = MotionPacingClock.recomputeWindowPacing()
            override fun componentHidden(e: ComponentEvent?) = MotionPacingClock.recomputeWindowPacing()
        }
        window.addWindowListener(windowListener)
        window.addWindowFocusListener(windowListener)
        window.addWindowStateListener(windowListener)
        window.addComponentListener(componentListener)
        MotionPacingClock.registerWindow(window)
        onDispose {
            window.removeWindowListener(windowListener)
            window.removeWindowFocusListener(windowListener)
            window.removeWindowStateListener(windowListener)
            window.removeComponentListener(componentListener)
            MotionPacingClock.unregisterWindow(window)
        }
    }
}

private class FloatSegment(
    val start: Float,
    val delta: Float,
    val target: Float,
    val startNanos: Long,
    val durationF: Float,
    val easing: Easing,
    val minStepNanos: Long,
)

private class PacedFloatDriver(
    initialValue: Float,
    private val uiScope: CoroutineScope,
) {
    val state = mutableFloatStateOf(initialValue)
    private var lastTarget = initialValue
    @Volatile
    private var segment: FloatSegment? = null
    @Volatile
    private var lastStepNanos = 0L

    fun setTarget(
        targetValue: Float,
        durationMs: Int,
        easing: Easing,
        reduced: Boolean,
        frameIntervalMs: Long,
    ) {
        if (reduced || durationMs <= 0) {
            segment = null
            lastTarget = targetValue
            MotionPacingClock.unregister(this)
            if (state.floatValue != targetValue) {
                state.floatValue = targetValue
            }
            return
        }
        if (targetValue == lastTarget && segment == null) {
            if (state.floatValue != targetValue) {
                state.floatValue = targetValue
            }
            return
        }
        if (targetValue == lastTarget) return
        lastTarget = targetValue
        val start = state.floatValue
        val delta = targetValue - start
        if (abs(delta) <= 0.0008f) {
            segment = null
            MotionPacingClock.unregister(this)
            state.floatValue = targetValue
            return
        }
        val now = System.nanoTime()
        lastStepNanos = now
        val seg = FloatSegment(
            start = start,
            delta = delta,
            target = targetValue,
            startNanos = now,
            durationF = durationMs.toFloat(),
            easing = easing,
            minStepNanos = if (frameIntervalMs <= PACED_ANIMATION_FRAME_MS) {
                0L
            } else {
                (frameIntervalMs - 2L).coerceAtLeast(0L) * 1_000_000L
            },
        )
        segment = seg
        MotionPacingClock.register(this, uiScope) { tickNow -> step(tickNow) }
    }

    private fun step(nowNanos: Long): Boolean {
        val seg = segment ?: return false
        if (seg.minStepNanos > 0L && nowNanos - lastStepNanos < seg.minStepNanos) {
            return true
        }
        lastStepNanos = nowNanos
        val elapsedMs = (nowNanos - seg.startNanos) / 1_000_000f
        val rawT = (elapsedMs / seg.durationF).coerceIn(0f, 1f)
        if (rawT >= 1f) {
            state.floatValue = seg.target
            if (segment === seg) segment = null
            return false
        }
        val next = seg.start + seg.delta * seg.easing.transform(rawT)
        if (abs(next - state.floatValue) > 0.0008f) {
            state.floatValue = next
        }
        return true
    }

    fun dispose() {
        segment = null
        MotionPacingClock.unregister(this)
    }
}

private class ColorSegment(
    val start: Color,
    val target: Color,
    val startNanos: Long,
    val durationF: Float,
    val easing: Easing,
    val minStepNanos: Long,
)

private class PacedColorDriver(
    initialValue: Color,
    private val uiScope: CoroutineScope,
) {
    val state = mutableStateOf(initialValue)
    private var lastTarget = initialValue
    @Volatile
    private var segment: ColorSegment? = null
    @Volatile
    private var lastStepNanos = 0L

    fun setTarget(
        targetValue: Color,
        durationMs: Int,
        easing: Easing,
        reduced: Boolean,
        frameIntervalMs: Long,
    ) {
        if (reduced || durationMs <= 0) {
            segment = null
            lastTarget = targetValue
            MotionPacingClock.unregister(this)
            if (state.value != targetValue) {
                state.value = targetValue
            }
            return
        }
        if (targetValue == lastTarget && segment == null) {
            if (state.value != targetValue) {
                state.value = targetValue
            }
            return
        }
        if (targetValue == lastTarget) return
        lastTarget = targetValue
        val start = state.value
        if (start.toArgb() == targetValue.toArgb()) {
            segment = null
            MotionPacingClock.unregister(this)
            state.value = targetValue
            return
        }
        val now = System.nanoTime()
        lastStepNanos = now
        val seg = ColorSegment(
            start = start,
            target = targetValue,
            startNanos = now,
            durationF = durationMs.toFloat(),
            easing = easing,
            minStepNanos = if (frameIntervalMs <= PACED_ANIMATION_FRAME_MS) {
                0L
            } else {
                (frameIntervalMs - 2L).coerceAtLeast(0L) * 1_000_000L
            },
        )
        segment = seg
        MotionPacingClock.register(this, uiScope) { tickNow -> step(tickNow) }
    }

    private fun step(nowNanos: Long): Boolean {
        val seg = segment ?: return false
        if (seg.minStepNanos > 0L && nowNanos - lastStepNanos < seg.minStepNanos) {
            return true
        }
        lastStepNanos = nowNanos
        val elapsedMs = (nowNanos - seg.startNanos) / 1_000_000f
        val rawT = (elapsedMs / seg.durationF).coerceIn(0f, 1f)
        if (rawT >= 1f) {
            state.value = seg.target
            if (segment === seg) segment = null
            return false
        }
        val next = lerp(seg.start, seg.target, seg.easing.transform(rawT))
        if (next.toArgb() != state.value.toArgb()) {
            state.value = next
        }
        return true
    }

    fun dispose() {
        segment = null
        MotionPacingClock.unregister(this)
    }
}

/**
 * 合拍节流浮点过渡状态（返回 [State]，供 `graphicsLayer` / `drawBehind` 延迟读取，零组合重组）。
 * 所有同时触发的动画经由 [MotionPacingClock] 合并为同一帧提交，完成后自动注销，静默态 0% GPU 占用。
 */
@Composable
fun rememberPacedFloatState(
    targetValue: Float,
    durationMs: Int,
    easing: Easing = FastOutSlowInEasing,
    reduced: Boolean = LocalReduceMotion.current,
    frameIntervalMs: Long = PACED_ANIMATION_FRAME_MS,
): State<Float> {
    val uiScope = rememberCoroutineScope()
    val driver = remember(uiScope) { PacedFloatDriver(targetValue, uiScope) }
    SideEffect {
        driver.setTarget(targetValue, durationMs, easing, reduced, frameIntervalMs)
    }
    DisposableEffect(driver) {
        onDispose { driver.dispose() }
    }
    return driver.state
}

/**
 * 合拍节流颜色过渡状态（返回 [State]，供 `drawBehind` / `drawWithCache` 延迟读取，零组合重组）。
 */
@Composable
fun rememberPacedColorState(
    targetValue: Color,
    durationMs: Int,
    easing: Easing = FastOutSlowInEasing,
    reduced: Boolean = LocalReduceMotion.current,
    frameIntervalMs: Long = PACED_ANIMATION_FRAME_MS,
): State<Color> {
    val uiScope = rememberCoroutineScope()
    val driver = remember(uiScope) { PacedColorDriver(targetValue, uiScope) }
    SideEffect {
        driver.setTarget(targetValue, durationMs, easing, reduced, frameIntervalMs)
    }
    DisposableEffect(driver) {
        onDispose { driver.dispose() }
    }
    return driver.state
}
