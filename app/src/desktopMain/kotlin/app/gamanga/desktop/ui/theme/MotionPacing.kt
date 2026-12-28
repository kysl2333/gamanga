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
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

// CONSTRAINT: 桌面端 Compose 无脏区局部重绘，所有并发微动效必须对齐到单一按需帧时钟并原子提交快照；
// 20ms (~50 FPS) 保证 140~240ms 短交互流畅无跳帧，同时将多控件并行动画合并为单拍 1 次整窗重绘，空闲态 0 协程 0 GPU。
internal const val PACED_ANIMATION_FRAME_MS = 20L

/**
 * 进程级按需动效合拍时钟：
 * - 所有活跃微动效（开关、悬停、按压、封面浮影、波浪等）在同一节拍内批量计算并原子提交单个 Compose Snapshot，
 *   彻底消除多协程独立 `delay` 相位错开导致的成倍整窗重绘；
 * - 全部动画收敛或注销后时钟协程立即退出，静默态 0% CPU / 0% GPU。
 */
internal object MotionPacingClock {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val activeDrivers = ConcurrentHashMap<Any, (Long) -> Boolean>()
    private val running = AtomicBoolean(false)

    fun register(key: Any, onTick: (nowNanos: Long) -> Boolean) {
        activeDrivers[key] = onTick
        ensureRunning()
    }

    fun unregister(key: Any) {
        activeDrivers.remove(key)
    }

    private fun ensureRunning() {
        if (!running.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (true) {
                    delay(PACED_ANIMATION_FRAME_MS)
                    if (activeDrivers.isEmpty()) {
                        running.set(false)
                        if (activeDrivers.isEmpty()) break
                        if (!running.compareAndSet(false, true)) break
                    }
                    val now = System.nanoTime()
                    try {
                        Snapshot.withMutableSnapshot {
                            val iter = activeDrivers.entries.iterator()
                            while (iter.hasNext()) {
                                val entry = iter.next()
                                val keepGoing = try {
                                    entry.value(now)
                                } catch (_: Throwable) {
                                    false
                                }
                                if (!keepGoing) {
                                    activeDrivers.remove(entry.key, entry.value)
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        // 快照与主线程并发写冲突时跳过本拍，下一拍继续收敛
                    }
                }
            } finally {
                running.set(false)
                if (activeDrivers.isNotEmpty()) {
                    ensureRunning()
                }
            }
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

private class PacedFloatDriver(initialValue: Float) {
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
            minStepNanos = (frameIntervalMs - 2L).coerceAtLeast(0L) * 1_000_000L,
        )
        segment = seg
        MotionPacingClock.register(this) { tickNow -> step(tickNow) }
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

private class PacedColorDriver(initialValue: Color) {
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
            minStepNanos = (frameIntervalMs - 2L).coerceAtLeast(0L) * 1_000_000L,
        )
        segment = seg
        MotionPacingClock.register(this) { tickNow -> step(tickNow) }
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
    val driver = remember { PacedFloatDriver(targetValue) }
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
    val driver = remember { PacedColorDriver(targetValue) }
    SideEffect {
        driver.setTarget(targetValue, durationMs, easing, reduced, frameIntervalMs)
    }
    DisposableEffect(driver) {
        onDispose { driver.dispose() }
    }
    return driver.state
}
