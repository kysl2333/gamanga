package app.gamanga.desktop.ui.detail

import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.ui.ChapterRow

internal const val CHAPTER_SEGMENT_THRESHOLD = 150
internal const val CHAPTER_SEGMENT_SIZE = 100

private val UNIT_NUMBER_REGEX = Regex("""(?i)(?:第\s*(\d+)|(\d+)\s*[话話回卷章]|(?:ch|vol|ep)\.?\s*(\d+))""")
private val FALLBACK_NUMBER_REGEX = Regex("""\d+""")

/** 从章节标题提取主序号（如 "901话" -> 901），无数字时返回 null。 */
internal fun extractChapterNumber(name: String): Int? {
    val unitMatch = UNIT_NUMBER_REGEX.find(name)
    if (unitMatch != null) {
        val raw = unitMatch.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
        raw?.toIntOrNull()?.let { return it }
    }
    return FALLBACK_NUMBER_REGEX.find(name)?.value?.toIntOrNull()
}

/**
 * 详情页超长章节目录的 UI 分段区间描述。
 *
 * 仅用于 UI 分段渲染切片，不改变底层完整章节列表、排序、缺章统计与批量下载选择范围。
 */
internal data class ChapterSegment(
    val index: Int,
    val startInclusive: Int,
    val endExclusive: Int,
    val label: String,
) {
    val count: Int get() = endExclusive - startInclusive

    fun containsDisplayIndex(displayIndex: Int): Boolean =
        displayIndex in startInclusive until endExclusive
}

/**
 * 基于真实章节标题序列自动生成分段标签（如 `901–1000`），无数字时回退 `#1–100`。
 */
internal fun buildChapterSegments(
    chapters: List<SourceChapter>,
    descending: Boolean,
    threshold: Int = CHAPTER_SEGMENT_THRESHOLD,
    segmentSize: Int = CHAPTER_SEGMENT_SIZE,
): List<ChapterSegment> {
    val totalCount = chapters.size
    if (totalCount <= threshold || threshold < 0 || segmentSize <= 0 || totalCount <= segmentSize) {
        return emptyList()
    }
    val segments = ArrayList<ChapterSegment>((totalCount + segmentSize - 1) / segmentSize)
    var start = 0
    var segIndex = 0
    while (start < totalCount) {
        val end = minOf(start + segmentSize, totalCount)
        val firstNum = extractChapterNumber(chapters[start].name)
        val lastNum = extractChapterNumber(chapters[end - 1].name)
        val label = if (firstNum != null && lastNum != null) {
            if (firstNum == lastNum) "$firstNum" else "$firstNum–$lastNum"
        } else {
            val fromOrd = if (descending) totalCount - start else start + 1
            val toOrd = if (descending) totalCount - end + 1 else end
            if (fromOrd == toOrd) "#$fromOrd" else "#$fromOrd–$toOrd"
        }
        segments += ChapterSegment(
            index = segIndex++,
            startInclusive = start,
            endExclusive = end,
            label = label,
        )
        start = end
    }
    return segments
}

/**
 * 按当前显示序切分超长章节目录；未超过 [threshold] 或不足两段时返回空列表表示不分段。
 */
internal fun buildChapterSegments(
    totalCount: Int,
    descending: Boolean,
    unitLabel: String = "话",
    threshold: Int = CHAPTER_SEGMENT_THRESHOLD,
    segmentSize: Int = CHAPTER_SEGMENT_SIZE,
): List<ChapterSegment> {
    if (totalCount <= threshold || threshold < 0 || segmentSize <= 0 || totalCount <= segmentSize) {
        return emptyList()
    }
    val segments = ArrayList<ChapterSegment>((totalCount + segmentSize - 1) / segmentSize)
    var start = 0
    var segIndex = 0
    while (start < totalCount) {
        val end = minOf(start + segmentSize, totalCount)
        val fromOrd: Int
        val toOrd: Int
        if (descending) {
            fromOrd = totalCount - start
            toOrd = totalCount - end + 1
        } else {
            fromOrd = start + 1
            toOrd = end
        }
        val label = if (fromOrd == toOrd) {
            "$fromOrd $unitLabel"
        } else {
            "$fromOrd–$toOrd $unitLabel"
        }
        segments += ChapterSegment(
            index = segIndex++,
            startInclusive = start,
            endExclusive = end,
            label = label,
        )
        start = end
    }
    return segments
}

/** 返回显示序下标 [displayIndex] 所在的分段序号；未分段或无进度时返回 -1。 */
internal fun segmentIndexForDisplay(segments: List<ChapterSegment>, displayIndex: Int): Int {
    if (segments.isEmpty() || displayIndex < 0) return -1
    return segments.indexOfFirst { it.containsDisplayIndex(displayIndex) }
}

/** 返回默认激活分段：有阅读进度时落到当前话所在段，否则落到首段（0）。 */
internal fun defaultSegmentIndex(segments: List<ChapterSegment>, savedDisplayIndex: Int): Int {
    if (segments.isEmpty()) return 0
    val found = segmentIndexForDisplay(segments, savedDisplayIndex)
    return if (found >= 0) found else 0
}

/**
 * 从全量 [fullRows] 中按章节显示下标区间 `[startChapterInclusive, endChapterExclusive)` 切片，
 * 保留段内全部缺章行以及紧邻段首章之前的跨段缺章提示行，避免分段边界丢失缺章提示且免去重复计算。
 */
internal fun sliceChapterRows(
    fullRows: List<ChapterRow>,
    startChapterInclusive: Int,
    endChapterExclusive: Int,
): List<ChapterRow> {
    if (fullRows.isEmpty() || startChapterInclusive >= endChapterExclusive) return emptyList()
    val out = ArrayList<ChapterRow>((endChapterExclusive - startChapterInclusive).coerceAtLeast(0) + 4)
    var seenChapters = 0
    var pendingLeadingGap: ChapterRow.Gap? = null
    for (row in fullRows) {
        when (row) {
            is ChapterRow.Gap -> {
                if (seenChapters == startChapterInclusive && startChapterInclusive > 0) {
                    pendingLeadingGap = row
                } else if (seenChapters in (startChapterInclusive + 1) until endChapterExclusive) {
                    out += row
                }
            }
            is ChapterRow.Item -> {
                if (seenChapters >= endChapterExclusive) break
                if (seenChapters >= startChapterInclusive) {
                    if (seenChapters == startChapterInclusive && pendingLeadingGap != null) {
                        out += pendingLeadingGap
                        pendingLeadingGap = null
                    }
                    out += row
                }
                seenChapters++
            }
        }
    }
    return out
}
