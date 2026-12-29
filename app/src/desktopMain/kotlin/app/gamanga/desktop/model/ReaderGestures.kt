package app.gamanga.desktop.model

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/** 阅读器手势与布局纯函数；UI 层仅调用，行为由 ReaderGesturesTest 锁定。 */

/** 竖向连续模式下「适应高度」的列宽，超宽图锁到视口宽，长条图不低于最小占比。 */
internal fun fitHeightColumnWidth(viewportWidth: Float, viewportHeight: Float, ratio: Float): Float {
    if (!viewportWidth.isFinite() || viewportWidth <= 0f) return 0f
    if (!viewportHeight.isFinite() || viewportHeight <= 0f || !ratio.isFinite() || ratio <= 0f) return viewportWidth
    val byHeight = viewportHeight * ratio
    return byHeight.coerceIn(viewportWidth * STRIP_MIN_WIDTH_FRACTION, viewportWidth)
}

internal const val STRIP_MIN_WIDTH_FRACTION = 0.4f

/** Compose 桌面端每格滚轮（1.0 行）在条漫模式下对应的舒适护眼滚动像素。 */
internal const val WHEEL_SCROLL_PX_PER_LINE = 240f

/** 沉浸模式中心轻点带占画面宽度的比例。 */
internal const val CENTER_TAP_FRACTION = 0.3f

internal fun inCenterTapBand(x: Float, width: Float): Boolean =
    width > 0f && abs(x - width / 2f) <= width * CENTER_TAP_FRACTION / 2f

internal enum class ChapterEdge { NONE, PREV, NEXT }

/** 条漫松手惯性的每秒速度保留比例。 */
internal const val FLING_FRICTION_PER_SECOND = 0.055f

/** 出手速度低于此值（px/s）不启动惯性，视作普通拖动松手。 */
internal const val FLING_MIN_VELOCITY = 400f

/** 惯性速度衰减到此阈值以下（px/s）停止（60Hz 约 0.4px/帧，柔和落停无急刹感）。 */
internal const val FLING_STOP_VELOCITY = 24f

/** 惯性速度上限（px/s），防止高回报率鼠标甩出极端瞬时速度。 */
internal const val FLING_MAX_VELOCITY = 3200f

/** 惯性最长持续时间（ms），兜底防止极端帧间隔下长尾拖延。 */
internal const val FLING_MAX_MS = 1800L

/** 平滑滚轮指数追赶时间常数（秒）、快速连续滚轮加速下限与收尾吸附阈值（px）。 */
internal const val WHEEL_SMOOTH_TAU_SECONDS = 0.055f
internal const val WHEEL_SMOOTH_FAST_TAU_SECONDS = 0.024f
internal const val WHEEL_SMOOTH_SNAP_PX = 0.5f
internal const val WHEEL_SPRING_SMOOTH_TIME_SECONDS = 0.068f
internal const val WHEEL_SPRING_FAST_SMOOTH_TIME_SECONDS = 0.032f
internal const val WHEEL_PENDING_MAX_PX = 8000f
internal const val PAGE_WHEEL_ACCUM_THRESHOLD = 0.8f
/** 刚触发滚轮缩放后的页模式翻页保护窗（ms），防止侧滚轮轻滚或远程桌面串发杂散纵向滚轮误翻页。 */
internal const val WHEEL_ZOOM_PAGE_GUARD_MS = 280L
/** 页模式分数滚轮累积静置归零时间（ms），避免零星微幅杂散滚动跨长时间慢慢累加触发翻页。 */
internal const val PAGE_WHEEL_ACCUM_RESET_MS = 450L
/** 页模式普通同向滚轮防微抖最小间隔（ms），仅滤除 18ms 内驱动单格抖动，支持高速甩滚轮瞬切。 */
internal const val PAGE_WHEEL_MIN_INTERVAL_MS = 18L
/** 分镜模式同向滚轮防连跳最小间隔（ms）。 */
internal const val GUIDED_WHEEL_MIN_INTERVAL_MS = 120L

internal fun flingDecayFactor(frictionPerSecond: Float, dtSeconds: Float): Float =
    frictionPerSecond.coerceIn(0f, 1f).pow(dtSeconds.coerceAtLeast(0f))

/**
 * 校验并归一化松手惯性初速度。
 *
 * CONSTRAINT: 松手速度与末帧拖拽方向相反时（减速手抖）必须归零，否则上滑松手会反向回弹。
 */
internal fun resolveFlingVelocity(rawVelocity: Float, lastDragDeltaY: Float): Float {
    val clamped = rawVelocity.coerceIn(-FLING_MAX_VELOCITY, FLING_MAX_VELOCITY)
    if (abs(clamped) < FLING_MIN_VELOCITY) return 0f
    val sameDir = lastDragDeltaY == 0f || (clamped > 0f) == (lastDragDeltaY > 0f)
    return if (sameDir) clamped else 0f
}

internal data class FlingStep(val scrollPx: Float, val nextVelocity: Float)

/**
 * 计算单帧惯性位移与衰减后速度（解析指数积分，与显示器刷新率无关）。
 *
 * CONSTRAINT: 拖拽是 scrollBy(-delta.y)，惯性步长必须取负与拖拽同向，差一个负号即反向回弹。
 */
internal fun stepFlingFrame(
    velocity: Float,
    dtSeconds: Float,
    frictionPerSecond: Float = FLING_FRICTION_PER_SECOND,
): FlingStep {
    val dt = dtSeconds.coerceIn(0.001f, 0.064f)
    val decay = flingDecayFactor(frictionPerSecond, dt)
    val nextVelocity = velocity * decay
    val k = -ln(frictionPerSecond.coerceIn(1e-4f, 0.9999f))
    val distance = velocity * (1f - decay) / k
    return FlingStep(scrollPx = -distance, nextVelocity = nextVelocity)
}

internal data class SmoothWheelStep(
    val scrollPx: Float,
    val remainingPendingPx: Float,
    val nextVelocityPxPerSec: Float,
)

/**
 * 临界阻尼弹簧平滑滚轮步进（零过冲、帧率无关解析解）：
 * 单格轻滚起步柔和、中段舒缓、尾段轻盈刹停；连续快滚自动缩短平滑时间保持跟手。
 */
internal fun stepSmoothWheelSpring(
    pendingPx: Float,
    velocityPxPerSec: Float,
    dtSeconds: Float,
): SmoothWheelStep {
    if (!pendingPx.isFinite()) return SmoothWheelStep(0f, 0f, 0f)
    val mag = abs(pendingPx)
    if (mag <= WHEEL_SMOOTH_SNAP_PX) {
        return SmoothWheelStep(scrollPx = pendingPx, remainingPendingPx = 0f, nextVelocityPxPerSec = 0f)
    }
    val dt = dtSeconds.coerceIn(0.001f, 0.064f)
    val smoothTime = if (mag <= 360f) {
        WHEEL_SPRING_SMOOTH_TIME_SECONDS
    } else {
        val ratio = ((mag - 360f) / 1400f).coerceIn(0f, 1f)
        WHEEL_SPRING_SMOOTH_TIME_SECONDS +
            (WHEEL_SPRING_FAST_SMOOTH_TIME_SECONDS - WHEEL_SPRING_SMOOTH_TIME_SECONDS) * ratio
    }
    val omega = 2f / smoothTime
    val u = omega * dt
    val decay = 1f / (1f + u + 0.48f * u * u + 0.235f * u * u * u)
    val curVel = if (velocityPxPerSec.isFinite()) velocityPxPerSec else 0f
    // curVel 与 pendingPx 同向（正=向后滚），对应余量 x 的衰减速度为 -curVel。
    val temp = (-curVel + omega * pendingPx) * dt
    val nextPending = (pendingPx + temp) * decay
    val nextVel = (curVel + omega * temp) * decay
    val crossedZero = (pendingPx > 0f && nextPending <= 0f) || (pendingPx < 0f && nextPending >= 0f)
    if (crossedZero || (abs(nextPending) <= WHEEL_SMOOTH_SNAP_PX && abs(nextVel) < 40f)) {
        return SmoothWheelStep(scrollPx = pendingPx, remainingPendingPx = 0f, nextVelocityPxPerSec = 0f)
    }
    return SmoothWheelStep(
        scrollPx = pendingPx - nextPending,
        remainingPendingPx = nextPending,
        nextVelocityPxPerSec = nextVel,
    )
}

/** 计算平滑滚轮在单帧内追赶的位移：常规轻滚柔和顺滑，连续猛滚自动加快收敛避免拖尾。 */
internal fun stepSmoothWheel(pendingPx: Float, dtSeconds: Float): Float {
    val mag = abs(pendingPx)
    if (mag <= WHEEL_SMOOTH_SNAP_PX) return pendingPx
    val dt = dtSeconds.coerceIn(0.001f, 0.064f)
    val tau = if (mag <= 600f) {
        WHEEL_SMOOTH_TAU_SECONDS
    } else {
        val ratio = ((mag - 600f) / 1800f).coerceIn(0f, 1f)
        WHEEL_SMOOTH_TAU_SECONDS + (WHEEL_SMOOTH_FAST_TAU_SECONDS - WHEEL_SMOOTH_TAU_SECONDS) * ratio
    }
    val step = pendingPx * (1f - exp(-dt / tau))
    return if (abs(pendingPx - step) <= WHEEL_SMOOTH_SNAP_PX) pendingPx else step
}

private const val EDGE_EPSILON = 2f

/** 判定单次像素滚动是否因打满边界而出现明显未消费量。 */
internal fun chapterEdge(requested: Float, consumed: Float): ChapterEdge {
    if (requested == 0f) return ChapterEdge.NONE
    if (abs(consumed) >= abs(requested) - EDGE_EPSILON) return ChapterEdge.NONE
    return if (requested > 0f) ChapterEdge.NEXT else ChapterEdge.PREV
}

/**
 * 条漫真实边界判定：结合未消费差值与列表实际可滚动能力。
 *
 * CONSTRAINT: 仅看 consumed < requested 在布局重测或异步抢占时会误判边界；
 * 必须确认对应方向已无法继续滚动才记为边界。
 */
internal fun verticalScrollEdge(
    requested: Float,
    consumed: Float,
    canScrollBackward: Boolean,
    canScrollForward: Boolean,
): ChapterEdge = when (chapterEdge(requested, consumed)) {
    ChapterEdge.PREV -> if (!canScrollBackward) ChapterEdge.PREV else ChapterEdge.NONE
    ChapterEdge.NEXT -> if (!canScrollForward) ChapterEdge.NEXT else ChapterEdge.NONE
    ChapterEdge.NONE -> ChapterEdge.NONE
}

/** 页模式边界判定；空列表（lastIndex < 0）一律不跳话。 */
internal fun pageChapterEdge(currentIndex: Int, lastIndex: Int, forward: Boolean): ChapterEdge = when {
    lastIndex < 0 -> ChapterEdge.NONE
    forward && currentIndex >= lastIndex -> ChapterEdge.NEXT
    !forward && currentIndex <= 0 -> ChapterEdge.PREV
    else -> ChapterEdge.NONE
}

/** Ctrl+滚轮、鼠标侧滚轮或远程工具映射的 Shift+纵向滚轮缩放增量（支持无级微调）；普通纵向滚轮返回 null。 */
internal fun wheelZoomStep(
    scrollY: Float,
    scrollX: Float,
    ctrl: Boolean,
    step: Float,
    shift: Boolean = false,
): Float? {
    val raw = when {
        ctrl && scrollY != 0f -> -scrollY
        !ctrl && scrollX != 0f -> scrollX
        // CONSTRAINT: 部分远程桌面与鼠标驱动会把横向侧滚轮转发为 Shift + 纵向滚轮，
        // 若未识别则会在页模式落入翻页分支导致慢滚缩放误翻页。
        !ctrl && shift && scrollY != 0f -> scrollY
        else -> return null
    }
    return if (abs(raw) < 1f) raw * step else if (raw > 0f) step else -step
}

/** 刚完成一次滚轮缩放后短窗内屏蔽杂散纵向翻页，避免侧滚轮回弹或远程桌面拆包抖动误翻页。 */
internal fun isWheelPageTurnGuardedAfterZoom(
    lastZoomAtMs: Long,
    nowMs: Long,
    guardMs: Long = WHEEL_ZOOM_PAGE_GUARD_MS,
): Boolean = lastZoomAtMs > 0L && nowMs >= lastZoomAtMs && (nowMs - lastZoomAtMs) < guardMs

/**
 * 页模式纵向滚轮方向映射。
 *
 * CONSTRAINT: 滚轮只看 scrollY（下滚=下一页），绝不随 RTL 反转。
 */
internal fun wheelPageForward(scrollY: Float): Boolean? = when {
    scrollY > 0f -> true
    scrollY < 0f -> false
    else -> null
}

/**
 * 页模式滚轮累积器：普通机械滚轮（单次 `|dy| >= threshold`）零延迟即时翻页；
 * 触控板或高精度无级滚轮产生的微小分数事件累加过阈值再翻页，避免轻划连跳十余页。
 *
 * @return `steps`（正=向后翻，负=向前翻，0=尚未达阈值）与更新后的剩余累积量。
 */
internal fun accumulatePageWheel(
    previousAccum: Float,
    deltaY: Float,
    threshold: Float = PAGE_WHEEL_ACCUM_THRESHOLD,
): Pair<Int, Float> {
    val safePrev = if (previousAccum.isFinite()) previousAccum else 0f
    if (!deltaY.isFinite() || deltaY == 0f || !threshold.isFinite() || threshold <= 0f) return 0 to safePrev
    // 反向滚动立刻清零旧方向残余，保证换向跟手
    val base = if (safePrev != 0f && (safePrev > 0f) != (deltaY > 0f)) 0f else safePrev
    // 机械滚轮整格事件（|dy| >= 1.0）保持 1 格 = 1 屏，防止 Windows 3 行滚轮单格连跳 3 页
    if (abs(deltaY) >= 1f) {
        return (if (deltaY > 0f) 1 else -1) to 0f
    }
    val next = base + deltaY
    return when {
        next >= threshold -> 1 to (next - threshold).coerceAtLeast(0f)
        next <= -threshold -> -1 to (next + threshold).coerceAtMost(0f)
        else -> 0 to next
    }
}

/**
 * 判断页模式滚轮是否处于同向防抖窗口内（反向滚动 0ms 放行）。
 */
internal fun isPageWheelTurnDebounced(
    lastStepAtMs: Long,
    lastForward: Boolean?,
    nowMs: Long,
    forward: Boolean,
    minIntervalMs: Long = PAGE_WHEEL_MIN_INTERVAL_MS,
): Boolean =
    lastStepAtMs > 0L &&
        lastForward == forward &&
        nowMs - lastStepAtMs in 0L until minIntervalMs

internal fun wheelPageTurnTarget(current: Int, pageCount: Int, spread: Int, forward: Boolean): Int =
    if (forward) (current + spread).coerceAtMost(lastSpreadStart(pageCount, spread))
    else (current - spread).coerceAtLeast(0)

internal fun lastSpreadStart(pageCount: Int, count: Int): Int {
    if (pageCount <= 0) return 0
    val safeCount = count.coerceAtLeast(1)
    val last = pageCount - 1
    return (last - last.mod(safeCount)).coerceAtLeast(0)
}

internal fun panLimit(zoom: Float, contentSize: Float, viewportSize: Float): Float =
    ((contentSize * zoom - viewportSize) / 2f).coerceAtLeast(0f)

internal fun clampPan(pan: Float, zoom: Float, contentSize: Float, viewportSize: Float): Float {
    val limit = panLimit(zoom, contentSize, viewportSize)
    return pan.coerceIn(-limit, limit)
}

/** 在章节边界同向蓄力满该像素（约两格滚轮）才切话，防止单格误触。 */
internal const val EDGE_JUMP_ACCUM_PX = 480f

/**
 * 更新章节边界蓄力值：离开边界归零，反向切换边界时清零重算，同向持续累加。
 */
internal fun edgeOverscroll(previous: Float, requested: Float, edge: ChapterEdge): Float = when (edge) {
    ChapterEdge.NONE -> 0f
    ChapterEdge.NEXT -> (if (previous > 0f) previous else 0f) + requested
    ChapterEdge.PREV -> (if (previous < 0f) previous else 0f) + requested
}

/**
 * 预加载窗口，空章节安全返回空区间。
 *
 * CONSTRAINT: size <= 0 时不可调用 coerceIn(0, size - 1)，否则抛出空区间异常。
 */
internal fun prefetchWindow(start: Int, size: Int, ahead: Int = 8): IntRange {
    if (size <= 0 || ahead <= 0) return IntRange.EMPTY
    val from = start.coerceIn(0, size - 1)
    return from until minOf(from + ahead, size)
}

internal fun prefetchWindowAfter(current: Int, size: Int, ahead: Int = 8): IntRange {
    if (size <= 0 || ahead <= 0) return IntRange.EMPTY
    if (current >= size - 1) return IntRange.EMPTY
    return prefetchWindow(current + 1, size, ahead)
}

internal fun shouldKeepEndPanelVisible(showEndPanel: Boolean, currentPage: Int, pageCount: Int): Boolean {
    if (!showEndPanel || pageCount <= 0) return showEndPanel
    return currentPage >= pageCount - 1
}
