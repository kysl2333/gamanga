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

/**
 * 控制内存中同时挂载的条漫章节上限，裁剪已远去的前置章节并计算需要补偿扣减的行数。
 * 仅当总段数超过 [maxKeep] 且当前章至少领先首段 2 话时裁剪，避免切边界来回抖动。
 */
internal fun trimStripChunks(
    chunks: List<StripChapterChunk>,
    activeChapterIndex: Int,
    maxKeep: Int = 3,
): Pair<List<StripChapterChunk>, Int> {
    if (chunks.size <= maxKeep) return chunks to 0
    val mutable = chunks.toMutableList()
    while (mutable.size > maxKeep && activeChapterIndex - mutable.first().chapterIndex >= 2) {
        mutable.removeAt(0)
    }
    if (mutable.size == chunks.size) return chunks to 0
    val removedRows = flattenStripFeed(chunks).size - flattenStripFeed(mutable).size
    return mutable to removedRows.coerceAtLeast(0)
}
