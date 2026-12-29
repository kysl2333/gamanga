package app.gamanga.desktop.ui.reader

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.model.ChapterEdge
import app.gamanga.desktop.model.EDGE_JUMP_ACCUM_PX
import app.gamanga.desktop.model.FLING_MAX_MS
import app.gamanga.desktop.model.FLING_STOP_VELOCITY
import app.gamanga.desktop.model.PAGE_WHEEL_ACCUM_RESET_MS
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.model.WHEEL_PENDING_MAX_PX
import app.gamanga.desktop.model.WHEEL_SCROLL_PX_PER_LINE
import app.gamanga.desktop.model.accumulatePageWheel
import app.gamanga.desktop.model.edgeOverscroll
import app.gamanga.desktop.model.isWheelPageTurnGuardedAfterZoom
import app.gamanga.desktop.model.resolveFlingVelocity
import app.gamanga.desktop.model.stepFlingFrame
import app.gamanga.desktop.model.stepSmoothWheelSpring
import app.gamanga.desktop.model.verticalScrollEdge
import app.gamanga.desktop.model.wheelZoomStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

// CONSTRAINT: 沿用 Compose MonotonicFrameClock (`withFrameNanos`) 驱动并在 2ms 门限节流，
// 释放 144Hz/240Hz 高刷屏满帧响应且避免单帧时钟抖动误丢帧。
private const val READER_SCROLL_MIN_STEP_NANOS = 2_000_000L

internal data class AutoScrollFrameStep(
    val effectiveDtSec: Double,
    val nextAvgDtSec: Double,
    val nextDebtSec: Double,
)

/**
 * 带缓帧保护的自动滚动步进：
 * - 正常帧与中度掉帧（<= 45ms，例如 DirectML 超分期间高刷屏掉至 30~60 FPS）保持 100% 真实时间步长，
 *   避免把正常 30~60 FPS 误判为卡顿导致速度腰斩或时快时慢；
 * - 仅对严重单帧卡顿（> 45ms，如纹理上传或 GC 停顿）限幅至 36ms，多余时间存入上限 80ms 的追赶池，
 *   并在后续正常帧以柔和的 +12% 速率平滑消化。
 */
internal fun paceAutoScrollFrame(
    rawDtSec: Double,
    avgDtSec: Double,
    debtSec: Double,
): AutoScrollFrameStep {
    if (avgDtSec <= 0.0) {
        val base = rawDtSec.coerceIn(1.0 / 240.0, 1.0 / 20.0)
        return AutoScrollFrameStep(base, base, 0.0)
    }
    if (rawDtSec > 0.045) {
        val capped = 0.036
        val missed = (rawDtSec.coerceAtMost(0.10) - capped).coerceAtLeast(0.0)
        val nextDebt = (debtSec + missed).coerceAtMost(0.08)
        return AutoScrollFrameStep(capped, avgDtSec, nextDebt)
    }
    if (rawDtSec > avgDtSec * 1.5) {
        return AutoScrollFrameStep(rawDtSec, avgDtSec, debtSec)
    }
    if (rawDtSec < avgDtSec * 0.6) {
        val nextAvg = (avgDtSec * 0.75 + rawDtSec * 0.25).coerceIn(1.0 / 240.0, 1.0 / 20.0)
        return AutoScrollFrameStep(rawDtSec, nextAvg, debtSec)
    }
    val nextAvg = avgDtSec * 0.9 + rawDtSec * 0.1
    val baseStep = nextAvg * 0.75 + rawDtSec * 0.25
    val catchUp = minOf(debtSec, nextAvg * 0.12)
    return AutoScrollFrameStep(
        effectiveDtSec = baseStep + catchUp,
        nextAvgDtSec = nextAvg,
        nextDebtSec = (debtSec - catchUp).coerceAtLeast(0.0),
    )
}

/**
 * 自动滚动帧间隔 EMA 平滑：保留给既有单测与无状态调用点。
 */
internal fun smoothAutoScrollDt(rawDtSec: Double, avgDtSec: Double): Pair<Double, Double> {
    val step = paceAutoScrollFrame(rawDtSec, avgDtSec, 0.0)
    return step.effectiveDtSec to step.nextAvgDtSec
}

/**
 * 条漫与页模式共用的阅读器滚动控制器。
 *
 * CONSTRAINT: 持有全局唯一的 [LazyListState]，所有拖拽、滚轮与惯性增量由唯一常驻协程
 * [runLoop] 顺序消费，彻底消除并发抢占 MutatorMutex 导致的增量吞没与回弹。
 */
internal class ReaderScrollController(
    val listState: LazyListState,
    private val isEmpty: () -> Boolean,
    private val smoothWheel: () -> Boolean = { true },
    private val onScrollUp: () -> Unit = {},
    private val onJumpChapter: (delta: Int, edge: ChapterEdge) -> Unit = { _, _ -> },
    private val onAutoScrollReachEnd: () -> Boolean = { false },
    private val instantNextEdge: () -> Boolean = { false },
    private val suppressNextEdge: () -> Boolean = { false },
    internal val logEnabled: Boolean = false,
    private val log: (String) -> Unit = {},
) {
    private inline fun debugLog(msg: () -> String) {
        if (logEnabled) log(msg())
    }
    companion object {
        const val AUTO_SCROLL_MIN_PX = 40f
        const val AUTO_SCROLL_MAX_PX = 600f
        const val AUTO_SCROLL_DEFAULT_PX = 160f
        const val AUTO_SCROLL_STEP_PX = 40f
        private const val FLING_FAST_ENTER_VELOCITY = 1200f
        private const val FLING_FAST_EXIT_VELOCITY = 520f
    }

    /** 章节边界蓄力像素（负=上一话，正=下一话），供 UI 展示提示并在超时后归零。 */
    var edgeAccum by mutableFloatStateOf(0f)

    var autoScrollEnabled by mutableStateOf(false)
    var autoScrollPaused by mutableStateOf(false)
    var autoScrollSpeedPx by mutableFloatStateOf(AUTO_SCROLL_DEFAULT_PX)

    /** 条漫处于高速滚轮/惯性滑行阶段，供未命中缓存页短暂避让，防止沿途页挤占解码带宽。 */
    var isFastScrolling by mutableStateOf(false)
        private set

    /** 条漫处于任意滚动/拖拽/滚轮/惯性/自动滚动运动态，供绘制阶段即时跳过 SKSL 着色器降低 GPU 占用。 */
    var isMotionActive by mutableStateOf(false)
        private set

    /** 滚动/自动滚动/跳转真正触碰 listState 前同步触发（用于先行落位条漫延迟布局缩放）。 */
    internal var onBeforeMotion: (() -> Unit)? = null

    private fun refreshMotionActive() {
        val active = dragSessionActive ||
            pendingDragX != 0f ||
            pendingDragY != 0f ||
            pendingWheelPx != 0f ||
            flingVelocity != 0f ||
            (autoScrollEnabled && !autoScrollPaused && !autoScrollParkedAtEnd && !isEmpty())
        if (isMotionActive != active) isMotionActive = active
    }

    fun startAutoScroll(speedPx: Float = autoScrollSpeedPx) {
        onBeforeMotion?.invoke()
        setAutoScrollSpeed(speedPx)
        autoScrollPaused = false
        autoScrollParkedAtEnd = false
        autoScrollEnabled = true
        refreshMotionActive()
        wakeup.trySend(Unit)
    }

    fun toggleAutoScrollPause() {
        if (!autoScrollEnabled) return
        autoScrollPaused = !autoScrollPaused
        if (!autoScrollPaused) autoScrollParkedAtEnd = false
        refreshMotionActive()
        if (!autoScrollPaused) wakeup.trySend(Unit)
    }

    fun stopAutoScroll() {
        autoScrollEnabled = false
        autoScrollPaused = false
        autoScrollParkedAtEnd = false
        refreshMotionActive()
        wakeup.trySend(Unit)
    }

    fun setAutoScrollSpeed(speedPx: Float) {
        autoScrollSpeedPx = speedPx.coerceIn(AUTO_SCROLL_MIN_PX, AUTO_SCROLL_MAX_PX)
    }

    fun notifyContentReady() {
        autoScrollParkedAtEnd = false
        if (autoScrollEnabled && !autoScrollPaused) {
            refreshMotionActive()
            wakeup.trySend(Unit)
        }
    }

    private var autoScrollParkedAtEnd = false

    private var pendingDragX = 0f
    private var pendingDragY = 0f
    private var activeCrossPan: ((Float) -> Unit)? = null
    private var pendingWheelPx = 0f
    private var wheelVelocityPxPerSec = 0f
    private var wheelCarryPx = 0.0
    private var flingVelocity = 0f
    private var flingElapsedMs = 0f
    private var lastDragFrameNanos = 0L
    private var dragSessionActive = false
    private var edgeTriggeredInDrag = false
    private var edgeJitterAwayAccum = 0f
    @Volatile
    var lastEdgeUpdateNanos: Long = 0L
        private set
    private var jumpAnimJob: Job? = null
    private val wakeup = Channel<Unit>(Channel.CONFLATED)

    fun onDragGestureStart() {
        dragSessionActive = true
        edgeTriggeredInDrag = false
        edgeJitterAwayAccum = 0f
        refreshMotionActive()
    }

    fun onDragGestureEnd() {
        dragSessionActive = false
        edgeTriggeredInDrag = false
        edgeJitterAwayAccum = 0f
        refreshMotionActive()
        wakeup.trySend(Unit)
    }

    /** 指针按下或外部接管时立即终止惯性、平滑滚轮与跳页动画。 */
    fun interruptMotion() {
        pendingWheelPx = 0f
        wheelVelocityPxPerSec = 0f
        wheelCarryPx = 0.0
        flingVelocity = 0f
        flingElapsedMs = 0f
        lastDragFrameNanos = 0L
        isFastScrolling = false
        jumpAnimJob?.cancel()
        jumpAnimJob = null
        refreshMotionActive()
    }

    /** 缩放等外部接管时一并终止惯性并暂停正在进行的自动滚动。 */
    fun interruptAndPauseAutoScroll() {
        interruptMotion()
        if (autoScrollEnabled && !autoScrollPaused) {
            toggleAutoScrollPause()
        }
    }

    /** 切话、切模式或退场时清空全部待处理运动，并可选清零边界蓄力。 */
    fun stopAll(clearEdge: Boolean = false) {
        pendingDragX = 0f
        pendingDragY = 0f
        activeCrossPan = null
        dragSessionActive = false
        edgeTriggeredInDrag = false
        edgeJitterAwayAccum = 0f
        interruptMotion()
        if (clearEdge) edgeAccum = 0f
        wakeup.trySend(Unit)
    }

    /** 合批入队拖拽增量（屏幕坐标位移），零分配唤醒消费循环。 */
    fun enqueueDrag(
        dx: Float,
        dy: Float,
        onCrossPan: ((Float) -> Unit)? = null,
    ) {
        interruptMotion()
        if (autoScrollEnabled && !autoScrollPaused) {
            autoScrollPaused = true
        }
        pendingDragX += dx
        pendingDragY += dy
        activeCrossPan = onCrossPan
        refreshMotionActive()
        // CONSTRAINT: 手指下拖（dy > 0）对应内容上滚（requested = -dy < 0），需收起末话结束面板。
        if (dy > 0f) onScrollUp()
        wakeup.trySend(Unit)
    }

    /** 入队条漫滚轮增量（正=往下看后页，负=往上看前页），反向滚动立即清零旧方向残余。 */
    fun enqueueWheel(requestedPx: Float) {
        if (requestedPx == 0f) return
        onBeforeMotion?.invoke()
        flingVelocity = 0f
        flingElapsedMs = 0f
        jumpAnimJob?.cancel()
        jumpAnimJob = null
        if (requestedPx < 0f) {
            onScrollUp()
            if (autoScrollEnabled && !autoScrollPaused) {
                autoScrollPaused = true
            }
        }
        if (pendingWheelPx != 0f && (pendingWheelPx > 0f) != (requestedPx > 0f)) {
            pendingWheelPx = 0f
            wheelVelocityPxPerSec = 0f
            wheelCarryPx = 0.0
        }
        pendingWheelPx = (pendingWheelPx + requestedPx).coerceIn(-WHEEL_PENDING_MAX_PX, WHEEL_PENDING_MAX_PX)
        if (abs(pendingWheelPx) > 900f) isFastScrolling = true
        refreshMotionActive()
        wakeup.trySend(Unit)
    }

    /** 拖拽松手后按归一化速度启动惯性滑行。 */
    fun startFling(rawVelocityY: Float, lastDragDeltaY: Float) {
        val flingEnabled = System.getProperty("gamanga.fling") != "0"
        val velocity = if (flingEnabled) resolveFlingVelocity(rawVelocityY, lastDragDeltaY) else 0f
        debugLog {
            "drag END vy=%.0f(raw=%.0f) lastDy=%.1f pos=%d accum=%.0f fling=%b".format(
                velocity, rawVelocityY, lastDragDeltaY, listState.firstVisibleItemIndex, edgeAccum, velocity != 0f
            )
        }
        if (velocity == 0f) {
            refreshMotionActive()
            return
        }
        flingVelocity = velocity
        flingElapsedMs = 0f
        if (abs(velocity) > FLING_FAST_ENTER_VELOCITY) isFastScrolling = true
        refreshMotionActive()
        wakeup.trySend(Unit)
    }

    /** 页模式滚轮撞边界时复用同一套蓄力逻辑。 */
    fun chargePageEdge(edge: ChapterEdge, forward: Boolean) {
        val requested = if (forward) WHEEL_SCROLL_PX_PER_LINE else -WHEEL_SCROLL_PX_PER_LINE
        recordEdge(edge, requested, consumed = 0f, tag = "page")
    }

    /** 进度条、按钮或页码跳转的瞬时定位，先打断已有惯性与滚轮，避免长话数平滑滚动耗时过久。 */
    fun jumpToItem(scope: CoroutineScope, targetIndex: Int) {
        onBeforeMotion?.invoke()
        stopAll()
        jumpAnimJob = scope.launch {
            try {
                listState.scrollToItem(targetIndex)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.w("Reader", "scrollToItem failed", e)
            }
        }
    }

    /** 唯一常驻消费循环：拖拽按 VSync 帧级合批锁会话、滚轮平滑/即时可配、惯性帧率无关衰减。 */
    suspend fun runLoop() {
        while (currentCoroutineContext().isActive) {
            if (dragSessionActive || pendingDragX != 0f || pendingDragY != 0f) {
                if (isEmpty()) {
                    pendingDragX = 0f
                    pendingDragY = 0f
                    refreshMotionActive()
                    wakeup.receive()
                    continue
                }
                runDragSession()
                continue
            }
            if (pendingWheelPx != 0f && !smoothWheel()) {
                val requested = pendingWheelPx
                pendingWheelPx = 0f
                if (!isEmpty()) {
                    applyDirectStep(requested = requested, tag = "wheel")
                }
                refreshMotionActive()
                continue
            }
            if (pendingWheelPx != 0f || flingVelocity != 0f) {
                if (isEmpty()) {
                    pendingWheelPx = 0f
                    flingVelocity = 0f
                    refreshMotionActive()
                    wakeup.receive()
                    continue
                }
                runMotionFrames()
                continue
            }
            if (autoScrollEnabled && !autoScrollPaused) {
                if (isEmpty()) {
                    refreshMotionActive()
                    wakeup.receive()
                    continue
                }
                runAutoScrollSession()
                continue
            }
            refreshMotionActive()
            wakeup.receive()
        }
    }

    private suspend fun runDragSession() {
        try {
            listState.scroll {
                while (currentCoroutineContext().isActive) {
                    if (pendingDragX == 0f && pendingDragY == 0f) {
                        if (!dragSessionActive) break
                        wakeup.receive()
                        continue
                    }
                    // CONSTRAINT: 按 VSync 对齐并在同一 Snapshot 事务内原子提交纵横双轴位移，
                    // 避免高回报率鼠标每帧反复抢占 MutatorMutex 引发画面撕裂与抖动。
                    withFrameNanos { lastDragFrameNanos = it }
                    val dx = pendingDragX
                    val dy = pendingDragY
                    val crossPan = activeCrossPan
                    pendingDragX = 0f
                    pendingDragY = 0f
                    if (dx == 0f && dy == 0f) continue
                    if (isEmpty()) continue
                    val consumed = androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                        val c = scrollBy(-dy)
                        if (dx != 0f && crossPan != null) {
                            crossPan(dx)
                        }
                        c
                    }
                    val edge = verticalScrollEdge(
                        requested = -dy,
                        consumed = consumed,
                        canScrollBackward = listState.canScrollBackward,
                        canScrollForward = listState.canScrollForward,
                    )
                    recordEdge(edge, -dy, consumed, tag = "drag")
                }
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
        } catch (e: Throwable) {
            pendingDragX = 0f
            pendingDragY = 0f
            AppLog.w("Reader", "drag scroll failed", e)
        } finally {
            refreshMotionActive()
        }
    }

    private suspend fun applyDirectStep(
        requested: Float,
        tag: String,
    ) {
        val consumed = scrollVertical(requested)
        val edge = verticalScrollEdge(
            requested = requested,
            consumed = consumed,
            canScrollBackward = listState.canScrollBackward,
            canScrollForward = listState.canScrollForward,
        )
        recordEdge(edge, requested, consumed, tag)
    }

    private suspend fun runMotionFrames() {
        var lastNanos = 0L
        var flingFrame = 0
        try {
            listState.scroll {
                while (currentCoroutineContext().isActive) {
                    if (pendingDragX != 0f || pendingDragY != 0f) break
                    if (isEmpty()) {
                        pendingWheelPx = 0f
                        flingVelocity = 0f
                        break
                    }
                    val useSmoothWheel = pendingWheelPx != 0f && smoothWheel()
                    if (!useSmoothWheel && flingVelocity == 0f) break

                    // CONSTRAINT: 快滑门控引入滞回区间，防止惯性减速后半段提前解除节流引发重型解码/超分上传打断尾段帧率。
                    val fastNow = if (isFastScrolling) {
                        abs(pendingWheelPx) > 180f || abs(flingVelocity) > FLING_FAST_EXIT_VELOCITY
                    } else {
                        abs(pendingWheelPx) > 900f || abs(flingVelocity) > FLING_FAST_ENTER_VELOCITY
                    }
                    if (isFastScrolling != fastNow) isFastScrolling = fastNow

                    val now = withFrameNanos { it }
                    if (pendingDragX != 0f || pendingDragY != 0f) break
                    if (pendingWheelPx == 0f && flingVelocity == 0f) break
                    if (lastNanos != 0L && now - lastNanos < READER_SCROLL_MIN_STEP_NANOS) continue
                    val prevNanos = lastNanos
                    val dt = if (prevNanos == 0L) {
                        val dragDelta = if (lastDragFrameNanos > 0L) now - lastDragFrameNanos else 0L
                        if (dragDelta in 2_000_000L..48_000_000L) {
                            (dragDelta / 1_000_000_000f)
                        } else {
                            1f / 60f
                        }
                    } else {
                        ((now - prevNanos) / 1_000_000_000f).coerceIn(0.001f, 0.064f)
                    }
                    lastNanos = now

                    if (pendingWheelPx != 0f && smoothWheel()) {
                        val totalPending = pendingWheelPx
                        val springStep = stepSmoothWheelSpring(totalPending, wheelVelocityPxPerSec, dt)
                        pendingWheelPx = springStep.remainingPendingPx
                        wheelVelocityPxPerSec = springStep.nextVelocityPxPerSec
                        wheelCarryPx += springStep.scrollPx.toDouble()
                        val intStep = if (wheelCarryPx >= 0.0) {
                            kotlin.math.floor(wheelCarryPx).toFloat()
                        } else {
                            kotlin.math.ceil(wheelCarryPx).toFloat()
                        }
                        if (abs(intStep) >= 1f || pendingWheelPx == 0f) {
                            val drawStep = if (pendingWheelPx == 0f) {
                                wheelCarryPx.toFloat().also { wheelCarryPx = 0.0 }
                            } else {
                                intStep.also { wheelCarryPx -= it.toDouble() }
                            }
                            if (drawStep != 0f) {
                                val consumed = scrollBy(drawStep)
                                val edge = verticalScrollEdge(
                                    requested = drawStep,
                                    consumed = consumed,
                                    canScrollBackward = listState.canScrollBackward,
                                    canScrollForward = listState.canScrollForward,
                                )
                                if (edge != ChapterEdge.NONE) {
                                    // 撞边界时一次性结算本次残余请求，避免平滑分帧拆散蓄力门槛。
                                    pendingWheelPx = 0f
                                    wheelVelocityPxPerSec = 0f
                                    wheelCarryPx = 0.0
                                    recordEdge(edge, totalPending, consumed, tag = "wheel")
                                } else if (abs(consumed) >= 0.5f && edgeAccum != 0f) {
                                    edgeAccum = 0f
                                }
                            }
                        }
                        continue
                    }

                    val v = flingVelocity
                    if (v != 0f) {
                        val effDt = dt.coerceIn(0.001f, 0.064f)
                        flingElapsedMs += effDt * 1000f
                        if (flingElapsedMs > FLING_MAX_MS || abs(v) <= FLING_STOP_VELOCITY) {
                            debugLog { "fling STOP(limit) elapsed=%.0f v=%.0f".format(flingElapsedMs, v) }
                            flingVelocity = 0f
                            break
                        }
                        val frame = stepFlingFrame(v, effDt)
                        // CONSTRAINT: 直接传递浮点位移交由 LazyListState 内部亚像素累积四舍五入消费，
                        // 消除外层 floor/ceil 截断与 1px 门槛导致的尾段 0/1/2px 抽搐拍频。
                        val step = frame.scrollPx
                        if (step != 0f) {
                            val consumed = scrollBy(step)
                            if (flingFrame++ % 3 == 0) {
                                debugLog {
                                    "fling f%d step=%.2f con=%.2f pos=%d off=%d".format(
                                        flingFrame, step, consumed,
                                        listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset
                                    )
                                }
                            }
                            // CONSTRAINT: 惯性尾段亚像素步长小于 EDGE_EPSILON (2px)，须按真实滚动能力与小容差撞墙短路防空转。
                            val hitWall = (step > 0f && !listState.canScrollForward && abs(consumed) < abs(step) - 0.05f) ||
                                (step < 0f && !listState.canScrollBackward && abs(consumed) < abs(step) - 0.05f)
                            if (hitWall) {
                                debugLog { "fling STOP(edge) step=%.2f con=%.2f".format(step, consumed) }
                                flingVelocity = 0f
                                break
                            }
                        }
                        flingVelocity = if (abs(frame.nextVelocity) <= FLING_STOP_VELOCITY) 0f else frame.nextVelocity
                        continue
                    }
                }
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
        } catch (e: Throwable) {
            pendingWheelPx = 0f
            wheelVelocityPxPerSec = 0f
            wheelCarryPx = 0.0
            flingVelocity = 0f
            flingElapsedMs = 0f
            AppLog.w("Reader", "motion scroll failed", e)
        } finally {
            lastDragFrameNanos = 0L
            if (isFastScrolling) isFastScrolling = false
            refreshMotionActive()
        }
    }

    /** 保持单一 scroll 会话，以缓帧保护 + 柔顺追赶池与整数像素精确累加推进，消除超分/翻译并发时的画面突跳。 */
    private suspend fun runAutoScrollSession() {
        var carryPx = 0.0
        var lastNanos = 0L
        var avgDt = 0.0
        var debtSec = 0.0
        var reachedEnd = false
        try {
            listState.scroll {
                while (currentCoroutineContext().isActive) {
                    if (pendingDragX != 0f || pendingDragY != 0f) break
                    if (pendingWheelPx != 0f || flingVelocity != 0f) break
                    if (!autoScrollEnabled || autoScrollPaused || isEmpty()) break

                    val now = withFrameNanos { it }
                    if (pendingDragX != 0f || pendingDragY != 0f) break
                    if (pendingWheelPx != 0f || flingVelocity != 0f) break
                    if (!autoScrollEnabled || autoScrollPaused || isEmpty()) break
                    if (lastNanos != 0L && now - lastNanos < READER_SCROLL_MIN_STEP_NANOS) continue

                    if (listState.layoutInfo.totalItemsCount == 0) {
                        lastNanos = now
                        continue
                    }

                    if (lastNanos == 0L) {
                        lastNanos = now
                        avgDt = 0.0
                        debtSec = 0.0
                        continue
                    }
                    val rawDt = ((now - lastNanos) / 1_000_000_000.0).coerceIn(0.001, 0.10)
                    lastNanos = now
                    val paced = paceAutoScrollFrame(rawDt, avgDt, debtSec)
                    avgDt = paced.nextAvgDtSec
                    debtSec = paced.nextDebtSec

                    carryPx += autoScrollSpeedPx.toDouble() * paced.effectiveDtSec
                    val intStep = kotlin.math.floor(carryPx + 1e-6).toFloat()
                    if (intStep >= 1f) {
                        val consumed = scrollBy(intStep)
                        carryPx = (carryPx - consumed.toDouble()).coerceAtLeast(0.0)
                        if (!listState.canScrollForward && consumed < 0.5f) {
                            reachedEnd = true
                            break
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            // CONSTRAINT: MutatorMutex 被外部 scroll/animateScrollToItem 抢占时会抛出 CancellationException，
            // 仅当当前协程本身失活时重抛，避免杀死常驻 runLoop。
            if (!currentCoroutineContext().isActive) throw e
            return
        } catch (e: Throwable) {
            AppLog.w("Reader", "auto scroll failed", e)
            return
        }
        if (reachedEnd && autoScrollEnabled && !autoScrollPaused) {
            val continued = onAutoScrollReachEnd()
            if (!continued) {
                stopAutoScroll()
            } else if (!listState.canScrollForward &&
                pendingDragX == 0f &&
                pendingDragY == 0f &&
                pendingWheelPx == 0f &&
                flingVelocity == 0f
            ) {
                // CONSTRAINT: 触底等待下一话页表追加或新章加载时停驻，避免每帧空转重复触发触底回调；
                // 页表就绪后由 notifyContentReady() 唤醒继续自动滚动。
                autoScrollParkedAtEnd = true
                refreshMotionActive()
                try {
                    wakeup.receive()
                } finally {
                    autoScrollParkedAtEnd = false
                    refreshMotionActive()
                }
            }
        }
    }

    private suspend fun scrollVertical(deltaPx: Float): Float {
        if (deltaPx == 0f) return 0f
        return try {
            var consumed = 0f
            listState.scroll { consumed = scrollBy(deltaPx) }
            consumed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.w("Reader", "vertical scroll failed", e)
            0f
        }
    }

    private fun recordEdge(edge: ChapterEdge, requested: Float, consumed: Float, tag: String) {
        if (edge == ChapterEdge.NEXT && suppressNextEdge()) {
            if (edgeAccum > 0f) edgeAccum = 0f
            return
        }
        // CONSTRAINT: 同一次连续左键拖拽已触发边界切话（含首话/末话提示）后锁存，
        // 避免手指继续按住拖动时反复清零再蓄力导致顶部/底部提示气泡持续闪烁。
        if (tag == "drag" && dragSessionActive && edgeTriggeredInDrag) {
            return
        }
        // 拖拽过程中手指累计反向位移不足 10px 视为手抖，不立刻清零蓄力值，防止气泡单帧闪灭。
        if (tag == "drag" && dragSessionActive && edge == ChapterEdge.NONE && edgeAccum != 0f) {
            edgeJitterAwayAccum += abs(requested)
            if (edgeJitterAwayAccum < 10f) {
                return
            }
            edgeJitterAwayAccum = 0f
        } else if (edge != ChapterEdge.NONE) {
            edgeJitterAwayAccum = 0f
        }
        val nextAccum = edgeOverscroll(edgeAccum, requested, edge)
        edgeAccum = nextAccum
        if (nextAccum != 0f) {
            lastEdgeUpdateNanos = System.nanoTime()
        }
        if (edge != ChapterEdge.NONE) {
            debugLog {
                "$tag UNDER req=%.1f con=%.1f edge=%s accum=%.0f pos=%d canBack=%b canFwd=%b".format(
                    requested, consumed, edge, edgeAccum,
                    listState.firstVisibleItemIndex,
                    listState.canScrollBackward,
                    listState.canScrollForward,
                )
            }
        }
        when (edge) {
            ChapterEdge.PREV -> if (edgeAccum <= -EDGE_JUMP_ACCUM_PX) {
                if (tag == "drag" && dragSessionActive) edgeTriggeredInDrag = true
                edgeAccum = 0f
                onJumpChapter(-1, ChapterEdge.PREV)
            }
            ChapterEdge.NEXT -> if (instantNextEdge() || edgeAccum >= EDGE_JUMP_ACCUM_PX) {
                if (tag == "drag" && dragSessionActive) edgeTriggeredInDrag = true
                edgeAccum = 0f
                onJumpChapter(+1, ChapterEdge.NEXT)
            }
            ChapterEdge.NONE -> Unit
        }
    }
}

/**
 * 阅读器外层统一滚轮通道：抢在子列表前于 Initial pass 消费，分发缩放 / 条漫滚动 / 页模式翻页。
 */
internal fun Modifier.readerWheelInput(
    controller: ReaderScrollController,
    mode: ReaderMode,
    horizontalAxis: Boolean = false,
    reverseHorizontal: Boolean = false,
    onZoomStep: (Float) -> Unit,
    onPageWheel: (forward: Boolean) -> Unit,
    onZoomStepAt: ((Float, Offset) -> Unit)? = null,
): Modifier = composed {
    val currentMode by rememberUpdatedState(mode)
    val horizontalAxisState by rememberUpdatedState(horizontalAxis)
    val reverseHorizontalState by rememberUpdatedState(reverseHorizontal)
    val onZoomStepState by rememberUpdatedState(onZoomStep)
    val onZoomStepAtState by rememberUpdatedState(onZoomStepAt)
    val onPageWheelState by rememberUpdatedState(onPageWheel)
    // CONSTRAINT: 挂在 Initial pass 并消费事件，杜绝与 LazyColumn 原生滚轮双重滚动；
    // 不将 pagesCount 纳入 key，避免条漫拼接/裁剪章节时重启滚轮协程并清零 pageWheelAccum。
    pointerInput(controller, currentMode) {
        var pageWheelAccum = 0f
        var lastZoomAtMs = 0L
        var lastPageWheelAtMs = 0L
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull() ?: continue
                val dy = change.scrollDelta.y
                val dx = change.scrollDelta.x
                if (dy == 0f && dx == 0f) continue
                event.changes.forEach { it.consume() }
                val nowMs = System.nanoTime() / 1_000_000L
                val zoomStep = wheelZoomStep(
                    scrollY = dy,
                    scrollX = dx,
                    ctrl = event.keyboardModifiers.isCtrlPressed,
                    step = ReaderSettings.ZOOM_STEP,
                    shift = event.keyboardModifiers.isShiftPressed,
                )
                when {
                    zoomStep != null -> {
                        pageWheelAccum = 0f
                        lastZoomAtMs = nowMs
                        controller.interruptMotion()
                        val anchored = onZoomStepAtState
                        if (anchored != null) {
                            anchored(zoomStep, change.position)
                        } else {
                            onZoomStepState(zoomStep)
                        }
                    }
                    currentMode == ReaderMode.VERTICAL -> {
                        pageWheelAccum = 0f
                        val effectiveDelta = when {
                            dy != 0f -> dy
                            horizontalAxisState -> if (reverseHorizontalState) -dx else dx
                            else -> 0f
                        }
                        if (effectiveDelta != 0f) {
                            controller.enqueueWheel(effectiveDelta * WHEEL_SCROLL_PX_PER_LINE)
                        }
                    }
                    else -> {
                        if (isWheelPageTurnGuardedAfterZoom(lastZoomAtMs, nowMs)) {
                            pageWheelAccum = 0f
                            continue
                        }
                        if (lastPageWheelAtMs > 0L && nowMs - lastPageWheelAtMs > PAGE_WHEEL_ACCUM_RESET_MS) {
                            pageWheelAccum = 0f
                        }
                        lastPageWheelAtMs = nowMs
                        controller.interruptMotion()
                        val (steps, nextAccum) = accumulatePageWheel(pageWheelAccum, dy)
                        pageWheelAccum = if (steps != 0) 0f else nextAccum
                        if (steps != 0) {
                            onPageWheelState(steps > 0)
                        }
                    }
                }
            }
        }
    }
}

/**
 * 条漫区域统一手势通道：Initial pass 接管拖拽与松手惯性，未拖过 touchSlop 判为轻点（左/中/右三分区）。
 */
internal fun Modifier.readerVerticalDragAndTap(
    controller: ReaderScrollController,
    onCrossPan: ((Float) -> Unit)? = null,
    horizontalAxis: Boolean = false,
    reverseHorizontal: Boolean = false,
    onDragStart: () -> Unit = {},
    onTapPrev: () -> Unit,
    onTapNext: () -> Unit,
    onTapCenter: () -> Unit,
    onDragStartLog: (downY: Float) -> Unit = {},
): Modifier = composed {
    val onCrossPanState by rememberUpdatedState(onCrossPan)
    val horizontalAxisState by rememberUpdatedState(horizontalAxis)
    val reverseHorizontalState by rememberUpdatedState(reverseHorizontal)
    val onDragStartState by rememberUpdatedState(onDragStart)
    val onTapPrevState by rememberUpdatedState(onTapPrev)
    val onTapNextState by rememberUpdatedState(onTapNext)
    val onTapCenterState by rememberUpdatedState(onTapCenter)
    val onDragStartLogState by rememberUpdatedState(onDragStartLog)
    // CONSTRAINT: key 固定为 controller，绝不把可变的副轴参数放进 key，否则比例学习改变列宽会中断正在进行的拖拽。
    pointerInput(controller) {
        val touchSlop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.isConsumed || currentEvent.buttons.isSecondaryPressed) return@awaitEachGesture
            controller.interruptMotion()
            var last = down.position
            var dragged = false
            var totalDx = 0f
            var totalDy = 0f
            var lastPrimaryDelta = 0f
            val crossPanNow = onCrossPanState
            val horizontalNow = horizontalAxisState
            val reverseNow = reverseHorizontalState
            val velocityTracker = VelocityTracker()
            velocityTracker.addPosition(down.uptimeMillis, down.position)

            var upConsumed = false
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: continue
                    if (!change.pressed) {
                        upConsumed = change.isConsumed
                        if (!dragged && !upConsumed) {
                            val finalEvent = awaitPointerEvent(PointerEventPass.Final)
                            val finalChange = finalEvent.changes.firstOrNull { it.id == down.id }
                            if (finalChange?.isConsumed == true) {
                                upConsumed = true
                            }
                        }
                        break
                    }
                    val delta = change.position - last
                    if (delta == Offset.Zero) continue
                    last = change.position
                    totalDx += delta.x
                    totalDy += delta.y
                    velocityTracker.addPosition(change.uptimeMillis, change.position)
                    if (!dragged && abs(totalDx) < touchSlop && abs(totalDy) < touchSlop) continue
                    if (!dragged) {
                        onDragStartState()
                        controller.onDragGestureStart()
                        onDragStartLogState(if (horizontalNow) down.position.x else down.position.y)
                    }
                    dragged = true
                    change.consume()
                    val primaryDelta = if (horizontalNow) {
                        if (reverseNow) -delta.x else delta.x
                    } else {
                        delta.y
                    }
                    val crossDelta = if (horizontalNow) delta.y else delta.x
                    lastPrimaryDelta = primaryDelta
                    controller.enqueueDrag(crossDelta, primaryDelta, onCrossPan = crossPanNow)
                }
            } finally {
                if (dragged) {
                    controller.onDragGestureEnd()
                }
            }

            if (dragged) {
                val velocity = velocityTracker.calculateVelocity()
                val primaryVelocity = if (horizontalNow) {
                    if (reverseNow) -velocity.x else velocity.x
                } else {
                    velocity.y
                }
                controller.startFling(primaryVelocity, lastPrimaryDelta)
            } else if (!down.isConsumed && !upConsumed) {
                val w = size.width.toFloat()
                val x = down.position.x
                when {
                    x < w / 3f -> onTapPrevState()
                    x > w * 2f / 3f -> onTapNextState()
                    else -> onTapCenterState()
                }
            }
        }
    }
}
