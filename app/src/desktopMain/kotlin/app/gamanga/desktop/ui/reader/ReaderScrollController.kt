package app.gamanga.desktop.ui.reader

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.model.ChapterEdge
import app.gamanga.desktop.model.EDGE_JUMP_ACCUM_PX
import app.gamanga.desktop.model.FLING_MAX_MS
import app.gamanga.desktop.model.FLING_STOP_VELOCITY
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.model.WHEEL_SCROLL_PX_PER_LINE
import app.gamanga.desktop.model.edgeOverscroll
import app.gamanga.desktop.model.resolveFlingVelocity
import app.gamanga.desktop.model.stepFlingFrame
import app.gamanga.desktop.model.stepSmoothWheel
import app.gamanga.desktop.model.verticalScrollEdge
import app.gamanga.desktop.model.wheelPageForward
import app.gamanga.desktop.model.wheelZoomStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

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
    private val log: (String) -> Unit = {},
) {
    /** 章节边界蓄力像素（负=上一话，正=下一话），供 UI 展示提示并在超时后归零。 */
    var edgeAccum by mutableFloatStateOf(0f)

    private var pendingDragX = 0f
    private var pendingDragY = 0f
    private var activeHScroll: ScrollState? = null
    private var pendingWheelPx = 0f
    private var flingVelocity = 0f
    private var flingElapsedMs = 0f
    private var jumpAnimJob: Job? = null
    private val wakeup = Channel<Unit>(Channel.CONFLATED)

    /** 指针按下或外部接管时立即终止惯性、平滑滚轮与跳页动画。 */
    fun interruptMotion() {
        pendingWheelPx = 0f
        flingVelocity = 0f
        flingElapsedMs = 0f
        jumpAnimJob?.cancel()
        jumpAnimJob = null
    }

    /** 切话、切模式或退场时清空全部待处理运动，并可选清零边界蓄力。 */
    fun stopAll(clearEdge: Boolean = false) {
        pendingDragX = 0f
        pendingDragY = 0f
        activeHScroll = null
        interruptMotion()
        if (clearEdge) edgeAccum = 0f
    }

    /** 合批入队拖拽增量（屏幕坐标位移），零分配唤醒消费循环。 */
    fun enqueueDrag(dx: Float, dy: Float, hScroll: ScrollState? = null) {
        interruptMotion()
        pendingDragX += dx
        pendingDragY += dy
        activeHScroll = hScroll
        // CONSTRAINT: 手指下拖（dy > 0）对应内容上滚（requested = -dy < 0），需收起末话结束面板。
        if (dy > 0f) onScrollUp()
        wakeup.trySend(Unit)
    }

    /** 入队条漫滚轮增量（正=往下看后页，负=往上看前页），反向滚动立即清零旧方向残余。 */
    fun enqueueWheel(requestedPx: Float) {
        if (requestedPx == 0f) return
        flingVelocity = 0f
        flingElapsedMs = 0f
        jumpAnimJob?.cancel()
        jumpAnimJob = null
        if (requestedPx < 0f) onScrollUp()
        if (pendingWheelPx != 0f && (pendingWheelPx > 0f) != (requestedPx > 0f)) {
            pendingWheelPx = 0f
        }
        pendingWheelPx += requestedPx
        wakeup.trySend(Unit)
    }

    /** 拖拽松手后按归一化速度启动惯性滑行。 */
    fun startFling(rawVelocityY: Float, lastDragDeltaY: Float) {
        val flingEnabled = System.getProperty("gamanga.fling") != "0"
        val velocity = if (flingEnabled) resolveFlingVelocity(rawVelocityY, lastDragDeltaY) else 0f
        log(
            "drag END vy=%.0f(raw=%.0f) lastDy=%.1f pos=%d accum=%.0f fling=%b".format(
                velocity, rawVelocityY, lastDragDeltaY, listState.firstVisibleItemIndex, edgeAccum, velocity != 0f
            )
        )
        if (velocity == 0f) return
        flingVelocity = velocity
        flingElapsedMs = 0f
        wakeup.trySend(Unit)
    }

    /** 页模式滚轮撞边界时复用同一套蓄力逻辑。 */
    fun chargePageEdge(edge: ChapterEdge, forward: Boolean) {
        val requested = if (forward) WHEEL_SCROLL_PX_PER_LINE else -WHEEL_SCROLL_PX_PER_LINE
        recordEdge(edge, requested, consumed = 0f, tag = "page")
    }

    /** 按钮、键盘或页码跳转的平滑跳页，先打断已有惯性与滚轮。 */
    fun animateToItem(scope: CoroutineScope, targetIndex: Int) {
        stopAll()
        jumpAnimJob = scope.launch {
            try {
                listState.animateScrollToItem(targetIndex)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.w("Reader", "animateScrollToItem failed", e)
            }
        }
    }

    /** 唯一常驻消费循环：拖拽 0 延迟合批、滚轮平滑/即时可配、惯性帧率无关衰减。 */
    suspend fun runLoop() {
        while (currentCoroutineContext().isActive) {
            if (pendingDragX != 0f || pendingDragY != 0f) {
                val dx = pendingDragX
                val dy = pendingDragY
                val hScroll = activeHScroll
                pendingDragX = 0f
                pendingDragY = 0f
                // CONSTRAINT: 空章/取图中不消费也不蓄力，避免换话瞬间误判边界连环跳话。
                if (!isEmpty()) {
                    applyDirectStep(requested = -dy, hScrollDelta = -dx, hScroll = hScroll, tag = "drag")
                }
                continue
            }
            if (pendingWheelPx != 0f && !smoothWheel()) {
                val requested = pendingWheelPx
                pendingWheelPx = 0f
                if (!isEmpty()) {
                    applyDirectStep(requested = requested, tag = "wheel")
                }
                continue
            }
            if (pendingWheelPx != 0f || flingVelocity != 0f) {
                if (isEmpty()) {
                    pendingWheelPx = 0f
                    flingVelocity = 0f
                    continue
                }
                runMotionFrames()
                continue
            }
            wakeup.receive()
        }
    }

    private suspend fun applyDirectStep(
        requested: Float,
        hScrollDelta: Float = 0f,
        hScroll: ScrollState? = null,
        tag: String,
    ) {
        val consumed = scrollVertical(requested)
        if (hScroll != null && hScrollDelta != 0f) {
            scrollHorizontal(hScroll, hScrollDelta)
        }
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
        while (currentCoroutineContext().isActive) {
            if (pendingDragX != 0f || pendingDragY != 0f) return
            if (isEmpty()) {
                pendingWheelPx = 0f
                flingVelocity = 0f
                return
            }
            val useSmoothWheel = pendingWheelPx != 0f && smoothWheel()
            if (!useSmoothWheel && flingVelocity == 0f) return

            val now = withFrameNanos { it }
            if (pendingDragX != 0f || pendingDragY != 0f) return
            val dt = if (lastNanos == 0L) {
                1f / 60f
            } else {
                ((now - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.064f)
            }
            lastNanos = now

            if (pendingWheelPx != 0f && smoothWheel()) {
                val totalPending = pendingWheelPx
                val step = stepSmoothWheel(totalPending, dt)
                pendingWheelPx -= step
                val consumed = scrollVertical(step)
                val edge = verticalScrollEdge(
                    requested = step,
                    consumed = consumed,
                    canScrollBackward = listState.canScrollBackward,
                    canScrollForward = listState.canScrollForward,
                )
                if (edge != ChapterEdge.NONE) {
                    // 撞边界时一次性结算本次残余请求，避免平滑分帧拆散蓄力门槛。
                    pendingWheelPx = 0f
                    recordEdge(edge, totalPending, consumed, tag = "wheel")
                } else if (abs(consumed) >= 0.5f && edgeAccum != 0f) {
                    edgeAccum = 0f
                }
                continue
            }

            val v = flingVelocity
            if (v != 0f) {
                flingElapsedMs += dt * 1000f
                if (flingElapsedMs > FLING_MAX_MS || abs(v) <= FLING_STOP_VELOCITY) {
                    log("fling STOP(limit) elapsed=%.0f v=%.0f".format(flingElapsedMs, v))
                    flingVelocity = 0f
                    return
                }
                val frame = stepFlingFrame(v, dt)
                val consumed = scrollVertical(frame.scrollPx)
                if (flingFrame++ % 3 == 0) {
                    log(
                        "fling f%d step=%.0f con=%.0f pos=%d off=%d".format(
                            flingFrame, frame.scrollPx, consumed,
                            listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset
                        )
                    )
                }
                if (abs(consumed) < abs(frame.scrollPx) - 1f) {
                    log("fling STOP(edge) step=%.0f con=%.0f".format(frame.scrollPx, consumed))
                    flingVelocity = 0f
                    return
                }
                flingVelocity = if (abs(frame.nextVelocity) <= FLING_STOP_VELOCITY) 0f else frame.nextVelocity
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

    private suspend fun scrollHorizontal(hScroll: ScrollState, deltaPx: Float) {
        try {
            hScroll.scroll { scrollBy(deltaPx) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLog.w("Reader", "horizontal scroll failed", e)
        }
    }

    private fun recordEdge(edge: ChapterEdge, requested: Float, consumed: Float, tag: String) {
        edgeAccum = edgeOverscroll(edgeAccum, requested, edge)
        if (edge != ChapterEdge.NONE) {
            log(
                "$tag UNDER req=%.1f con=%.1f edge=%s accum=%.0f pos=%d canBack=%b canFwd=%b".format(
                    requested, consumed, edge, edgeAccum,
                    listState.firstVisibleItemIndex,
                    listState.canScrollBackward,
                    listState.canScrollForward,
                )
            )
        }
        when (edge) {
            ChapterEdge.PREV -> if (edgeAccum <= -EDGE_JUMP_ACCUM_PX) {
                edgeAccum = 0f
                onJumpChapter(-1, ChapterEdge.PREV)
            }
            ChapterEdge.NEXT -> if (edgeAccum >= EDGE_JUMP_ACCUM_PX) {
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
    pagesCount: Int,
    onZoomStep: (Float) -> Unit,
    onPageWheel: (forward: Boolean) -> Unit,
): Modifier = composed {
    val currentMode by rememberUpdatedState(mode)
    val onZoomStepState by rememberUpdatedState(onZoomStep)
    val onPageWheelState by rememberUpdatedState(onPageWheel)
    // CONSTRAINT: 挂在 Initial pass 并消费事件，杜绝与 LazyColumn 原生滚轮双重滚动；
    // key 带入 pagesCount 与现算边界形成双保险，避免闭包持有空章快照。
    pointerInput(controller, currentMode, pagesCount) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull() ?: continue
                val dy = change.scrollDelta.y
                val dx = change.scrollDelta.x
                if (dy == 0f && dx == 0f) continue
                event.changes.forEach { it.consume() }
                val zoomStep = wheelZoomStep(
                    scrollY = dy,
                    scrollX = dx,
                    ctrl = event.keyboardModifiers.isCtrlPressed,
                    step = ReaderSettings.ZOOM_STEP,
                )
                when {
                    zoomStep != null -> {
                        controller.interruptMotion()
                        onZoomStepState(zoomStep)
                    }
                    currentMode == ReaderMode.VERTICAL -> {
                        controller.enqueueWheel(dy * WHEEL_SCROLL_PX_PER_LINE)
                    }
                    else -> {
                        controller.interruptMotion()
                        wheelPageForward(dy)?.let { onPageWheelState(it) }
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
    hScroll: ScrollState,
    needsHScroll: Boolean,
    onTapPrev: () -> Unit,
    onTapNext: () -> Unit,
    onTapCenter: () -> Unit,
    onDragStartLog: (downY: Float) -> Unit = {},
): Modifier = composed {
    val needsHScrollState by rememberUpdatedState(needsHScroll)
    val hScrollState by rememberUpdatedState(hScroll)
    val onTapPrevState by rememberUpdatedState(onTapPrev)
    val onTapNextState by rememberUpdatedState(onTapNext)
    val onTapCenterState by rememberUpdatedState(onTapCenter)
    val onDragStartLogState by rememberUpdatedState(onDragStartLog)
    // CONSTRAINT: key 固定为 controller，绝不把 needsHScroll 放进 key，否则比例学习改变列宽会中断正在进行的拖拽。
    pointerInput(controller) {
        val touchSlop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            controller.interruptMotion()
            var last = down.position
            var dragged = false
            var totalDx = 0f
            var totalDy = 0f
            var lastDy = 0f
            val hScrollNow = if (needsHScrollState) hScrollState else null
            val velocityTracker = VelocityTracker()
            velocityTracker.addPosition(down.uptimeMillis, down.position)

            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: continue
                if (!change.pressed) break
                val delta = change.position - last
                if (delta == Offset.Zero) continue
                last = change.position
                totalDx += delta.x
                totalDy += delta.y
                velocityTracker.addPosition(change.uptimeMillis, change.position)
                if (!dragged && abs(totalDx) < touchSlop && abs(totalDy) < touchSlop) continue
                if (!dragged) onDragStartLogState(down.position.y)
                dragged = true
                change.consume()
                lastDy = delta.y
                controller.enqueueDrag(delta.x, delta.y, hScrollNow)
            }

            if (dragged) {
                controller.startFling(velocityTracker.calculateVelocity().y, lastDy)
            } else {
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
