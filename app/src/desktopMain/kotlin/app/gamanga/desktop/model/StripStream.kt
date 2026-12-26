package app.gamanga.desktop.model

import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceChapter

/** 条漫瀑布流中的单个章节切片。 */
internal data class StripChapterChunk(
    val chapterIndex: Int,
    val chapter: SourceChapter,
    val pages: List<PageImage>,
)

/** 条漫瀑布流展开后的列表行：章节提示隔断或单页图片。 */
internal sealed class StripFeedRow {
    abstract val chapterIndex: Int
    abstract val key: String

    data class Divider(
        override val chapterIndex: Int,
        val chapterName: String,
        val prevChapterName: String?,
    ) : StripFeedRow() {
        override val key: String = "div:$chapterIndex"
    }

    data class Page(
        override val chapterIndex: Int,
        val pageIndex: Int,
        val pageCount: Int,
        val page: PageImage,
    ) : StripFeedRow() {
        override val key: String = "p:$chapterIndex:$pageIndex:${page.url}"
    }
}

/**
 * 将条漫章节切片展平为渲染行。
 * 首段直接展开图片；后续每段前插入章节提示隔断，不中断滚动流。
 */
internal fun flattenStripFeed(chunks: List<StripChapterChunk>): List<StripFeedRow> {
    if (chunks.isEmpty()) return emptyList()
    val rows = ArrayList<StripFeedRow>(chunks.sumOf { it.pages.size + 1 })
    var prevVisible: StripChapterChunk? = null
    chunks.forEach { chunk ->
        if (chunk.pages.isEmpty()) return@forEach
        if (prevVisible != null) {
            rows += StripFeedRow.Divider(
                chapterIndex = chunk.chapterIndex,
                chapterName = chunk.chapter.name,
                prevChapterName = prevVisible.chapter.name,
            )
        }
        val count = chunk.pages.size
        chunk.pages.forEachIndexed { pageIdx, page ->
            rows += StripFeedRow.Page(
                chapterIndex = chunk.chapterIndex,
                pageIndex = pageIdx,
                pageCount = count,
                page = page,
            )
        }
        prevVisible = chunk
    }
    return rows
}

/** 将 LazyColumn 首可见下标映射为 (chapterIndex, pageIndex)。 */
internal fun locateStripRow(rows: List<StripFeedRow>, firstVisibleIndex: Int): Pair<Int, Int>? {
    if (rows.isEmpty()) return null
    return when (val row = rows[firstVisibleIndex.coerceIn(0, rows.lastIndex)]) {
        is StripFeedRow.Divider -> row.chapterIndex to 0
        is StripFeedRow.Page -> row.chapterIndex to row.pageIndex
    }
}

/** 纯算术计算条漫流展平后的总行数，避免裁剪时构造完整临时 Feed 列表。 */
internal fun countStripFeedRows(chunks: List<StripChapterChunk>): Int {
    var rows = 0
    var emittedChunks = 0
    for (chunk in chunks) {
        if (chunk.pages.isEmpty()) continue
        if (emittedChunks > 0) rows += 1
        rows += chunk.pages.size
        emittedChunks += 1
    }
    return rows
}

/**
 * 控制内存中同时挂载的条漫章节上限，裁剪已远去的前置章节并计算需要补偿扣减的行数。
 * 仅当总段数超过 [maxKeep] 且当前章在流中至少领先首段 2 个位置时裁剪，兼容升序/降序及跨卷章节号。
 */
internal fun trimStripChunks(
    chunks: List<StripChapterChunk>,
    activeChapterIndex: Int,
    maxKeep: Int = 3,
): Pair<List<StripChapterChunk>, Int> {
    val keep = maxKeep.coerceAtLeast(1)
    if (chunks.size <= keep) return chunks to 0
    val activePos = chunks.indexOfFirst { it.chapterIndex == activeChapterIndex }
    if (activePos < 2) return chunks to 0
    val dropCount = minOf(chunks.size - keep, activePos - 1)
    if (dropCount <= 0) return chunks to 0
    val kept = chunks.drop(dropCount)
    val removedRows = countStripFeedRows(chunks) - countStripFeedRows(kept)
    return kept to removedRows.coerceAtLeast(0)
}

/** 章节切换来源，用于区分自然读完跨章与手动跳章。 */
internal enum class ChapterJumpReason {
    /** 用户主动点选目录、快捷键或工具栏按钮切章。 */
    MANUAL,
    /** 单页/双页或滚屏到达章末边缘触发的翻章。 */
    EDGE_REACHED,
    /** 自动滚屏到达章末触发的翻章。 */
    AUTO_SCROLL_END,
}

/** 判断某章是否已实际观察到尾页（兼容短章与尾页容忍窗口）。 */
internal fun hasObservedChapterTail(
    observedMaxPage: Int?,
    pageCount: Int,
    tailTolerance: Int = 2,
): Boolean {
    if (observedMaxPage == null || pageCount <= 0) return false
    val threshold = (pageCount - tailTolerance.coerceAtLeast(1)).coerceAtLeast(0)
    return observedMaxPage >= threshold
}

/**
 * 判断切章离开当前章时是否应将该章标记为已读。
 *
 * CONSTRAINT: 手动跳章（快捷键/按钮）绝不把离开的章标为已读或改写其进度到尾页；
 * 仅在到达章末边缘/自动滚屏自然向前跨章且实际观察到尾页时才标已读。
 */
internal fun shouldMarkReadOnJump(
    delta: Int,
    reason: ChapterJumpReason,
    observedMaxPage: Int?,
    pageCount: Int,
    tailTolerance: Int = 2,
): Boolean {
    if (delta <= 0 || reason == ChapterJumpReason.MANUAL) return false
    return hasObservedChapterTail(observedMaxPage, pageCount, tailTolerance)
}

/** 条漫无缝跨章时的旧章落库决策。 */
internal data class StripTransitionDecision(
    val isForward: Boolean,
    val shouldMarkPrevRead: Boolean,
    val prevProgressPage: Int?,
)

/**
 * 评估条漫无缝滚屏从 [fromChapterIndex] 切换到 [toChapterIndex] 时，对离开章节的进度与已读判定。
 *
 * CONSTRAINT: 仅当自然向前跨章（与相邻下一话一致或流内顺序向前）且实际观察到前章尾页时才标记已读；
 * 反向回滚或未观察到尾页时绝不误标已读，也不把进度跳写到尾页。
 */
internal fun evaluateStripChapterTransition(
    chunks: List<StripChapterChunk>,
    fromChapterIndex: Int,
    toChapterIndex: Int,
    expectedNextChapterIndex: Int,
    observedMaxPage: Int?,
    prevPageCount: Int,
    tailTolerance: Int = 2,
): StripTransitionDecision {
    val fromPos = chunks.indexOfFirst { it.chapterIndex == fromChapterIndex }
    val toPos = chunks.indexOfFirst { it.chapterIndex == toChapterIndex }
    val isForward = (expectedNextChapterIndex >= 0 && toChapterIndex == expectedNextChapterIndex) ||
        (fromPos >= 0 && toPos > fromPos)
    val observedTail = hasObservedChapterTail(observedMaxPage, prevPageCount, tailTolerance)
    val markRead = isForward && observedTail
    val prevPage = when {
        prevPageCount <= 0 -> null
        markRead -> prevPageCount - 1
        observedMaxPage != null -> observedMaxPage.coerceIn(0, prevPageCount - 1)
        else -> null
    }
    return StripTransitionDecision(
        isForward = isForward,
        shouldMarkPrevRead = markRead,
        prevProgressPage = prevPage,
    )
}
