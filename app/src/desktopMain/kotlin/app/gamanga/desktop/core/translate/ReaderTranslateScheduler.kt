package app.gamanga.desktop.core.translate

import app.gamanga.desktop.model.ReaderMode
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicBoolean

internal class TranslateJobTrack(
    val isPrefetch: Boolean,
    val promotedToForeground: AtomicBoolean = AtomicBoolean(false),
    val promotedSignal: CompletableDeferred<Unit> = CompletableDeferred(),
) {
    fun promote() {
        promotedToForeground.set(true)
        promotedSignal.complete(Unit)
    }
}

internal data class PageChangeTranslatePlan(
    /** 正在后台预译、但刚刚进入当前可见页集合的页码（无损晋升为前台高优，绝不取消重算）。 */
    val promotePages: List<Int>,
    /** 必须立即取消以让位给当前显示页或清理滑出窗口的页码。 */
    val cancelPages: List<Int>,
)

/**
 * 阅读器 AI 翻译调度纯函数集合：
 * - 当前显示页拥有绝对优先级：翻页瞬间立刻取消阻挡通道的离屏页（免费模式下含已离屏旧前台页），已在预译中的可见页无损晋升；
 * - 统一收紧翻页防抖延迟，减少首帧空白等待。
 */
internal object ReaderTranslateScheduler {

    fun computeTurnPageDebounceMs(mode: ReaderMode, hasNeedCurrent: Boolean): Long = when {
        !hasNeedCurrent -> 180L
        mode == ReaderMode.VERTICAL -> 200L
        else -> 140L
    }

    fun planPageChangeActions(
        activeJobs: Map<Int, Boolean>,
        visiblePages: List<Int>,
        translatedPages: Set<Int>,
        isFreeMode: Boolean,
        isDoubleMode: Boolean,
        prefetchNext: Boolean,
    ): PageChangeTranslatePlan {
        if (visiblePages.isEmpty() || activeJobs.isEmpty()) {
            return PageChangeTranslatePlan(emptyList(), emptyList())
        }
        val visibleSet = visiblePages.toSet()
        val promotePages = ArrayList<Int>()
        val cancelSet = LinkedHashSet<Int>()

        activeJobs.forEach { (pageIdx, isPrefetch) ->
            if (pageIdx in visibleSet && isPrefetch) {
                promotePages.add(pageIdx)
            }
        }

        val minVis = visiblePages.min()
        val maxVis = visiblePages.max()
        val keepAhead = when {
            isDoubleMode -> if (prefetchNext) 4 else 2
            else -> if (prefetchNext) 3 else 2
        }
        val keepMin = (minVis - 1).coerceAtLeast(0)
        val keepMax = maxVis + keepAhead
        val hasPendingVisible = visiblePages.any { it !in translatedPages }

        if (isFreeMode) {
            // CONSTRAINT: 免费接口仅有单并发通道；只要当前可见页尚未译完，立刻取消所有离屏任务（含旧前台页）让位。
            activeJobs.keys.forEach { pageIdx ->
                if (pageIdx !in visibleSet && (hasPendingVisible || pageIdx !in keepMin..keepMax)) {
                    cancelSet.add(pageIdx)
                }
            }
        } else {
            val activePrefetchOutside = ArrayList<Int>()
            activeJobs.forEach { (pageIdx, isPrefetch) ->
                if (pageIdx !in visibleSet) {
                    if (pageIdx !in keepMin..keepMax) {
                        cancelSet.add(pageIdx)
                    } else if (isPrefetch) {
                        activePrefetchOutside.add(pageIdx)
                    }
                }
            }
            if (hasPendingVisible && activePrefetchOutside.size > 2) {
                activePrefetchOutside
                    .sortedBy { kotlin.math.abs(it - maxVis) }
                    .drop(2)
                    .forEach { cancelSet.add(it) }
            }
        }

        return PageChangeTranslatePlan(
            promotePages = promotePages.sorted(),
            cancelPages = cancelSet.sorted(),
        )
    }
}
