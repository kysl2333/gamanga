package app.gamanga.desktop.model

/**
 * 双页与跨页排版规划纯函数：支持跨页宽图自动独占居中与首页单页封面偏移。
 */
internal const val WIDE_PAGE_RATIO_THRESHOLD = 1.1f

internal fun planSpreads(
    ratios: List<Float?>,
    mode: ReaderMode,
    coverOffset: Boolean = false,
    wideThreshold: Float = WIDE_PAGE_RATIO_THRESHOLD,
): List<IntRange> {
    if (ratios.isEmpty()) return emptyList()
    if (mode != ReaderMode.DOUBLE) return ratios.indices.map { it..it }
    val spreads = mutableListOf<IntRange>()
    var i = 0
    if (coverOffset) {
        spreads += 0..0
        i = 1
    }
    while (i < ratios.size) {
        val currentRatio = ratios[i] ?: 0f
        if (currentRatio >= wideThreshold) {
            spreads += i..i
            i += 1
        } else if (i + 1 < ratios.size) {
            val nextRatio = ratios[i + 1] ?: 0f
            if (nextRatio >= wideThreshold) {
                spreads += i..i
                i += 1
            } else {
                spreads += i..(i + 1)
                i += 2
            }
        } else {
            spreads += i..i
            i += 1
        }
    }
    return spreads
}

internal fun spreadIndexForPage(spreads: List<IntRange>, page: Int): Int {
    if (spreads.isEmpty()) return -1
    val found = spreads.indexOfFirst { page in it }
    if (found >= 0) return found
    return if (page < spreads.first().first) 0 else spreads.lastIndex
}

internal fun spreadRangeForPage(spreads: List<IntRange>, page: Int): IntRange? {
    val idx = spreadIndexForPage(spreads, page)
    return if (idx >= 0) spreads[idx] else null
}

internal fun stepSpreadStart(spreads: List<IntRange>, currentPage: Int, forward: Boolean): Int {
    if (spreads.isEmpty()) return 0
    val idx = spreadIndexForPage(spreads, currentPage)
    val nextIdx = (idx + if (forward) 1 else -1).coerceIn(0, spreads.lastIndex)
    return spreads[nextIdx].first
}

internal fun spreadChapterEdge(spreads: List<IntRange>, currentPage: Int, forward: Boolean): ChapterEdge {
    if (spreads.isEmpty()) return ChapterEdge.NONE
    val idx = spreadIndexForPage(spreads, currentPage)
    return when {
        !forward && idx <= 0 -> ChapterEdge.PREV
        forward && idx >= spreads.lastIndex -> ChapterEdge.NEXT
        else -> ChapterEdge.NONE
    }
}
