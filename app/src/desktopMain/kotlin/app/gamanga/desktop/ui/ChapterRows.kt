package app.gamanga.desktop.ui

import app.gamanga.desktop.source.SourceChapter
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * 章节列表的一行：要么是一章，要么是「编号跳空」提示行。
 *
 * 示例：某些源的章节列表从 286 直接跳到 290，缺的 287-289 在列表里
 * 毫无提示。源站缺话时（下架/审核）就在这里插一行说明缺了几话。
 */
sealed interface ChapterRow {

    /** LazyColumn 的稳定 key：章节用章节 id，提示行用前后两章的 id 拼（同一空档只此一个）。 */
    val key: String

    data class Item(val chapter: SourceChapter) : ChapterRow {
        override val key: String get() = chapter.id
    }

    /**
     * 编号跳空提示行。[prevId] / [nextId] 是**列表顺序**上的前后章（正倒序都可能是大的在前），
     * 仅用于拼 key；[text] 恒按从小到大描述区间。
     */
    data class Gap(
        val prevId: String,
        val nextId: String,
        val text: String,
        val keySuffix: String = "",
    ) : ChapterRow {
        override val key: String
            get() = if (keySuffix.isEmpty()) "gap:$prevId>$nextId" else "gap:$prevId>$nextId#$keySuffix"
    }
}

/** 编号差判定阈值：差 >1 才算跳空（差 1 = 连续）。留 ε 防二进制小数误差。 */
private const val GAP_EPS = 1e-9
// CONSTRAINT: 排除紧跟日期/时间/比例量词的前导数字（如「7月10日」「2026年」「100%」），负向前瞻同时禁止数字与小数点以防多位数正则回溯。
private val LEADING_NUMBER_REGEX = Regex("""^(\d+(?:\.\d+)?)(?![\d.月年日号號天时時分秒%％万萬亿億])""")
private val PREFIXED_CHAPTER_REGEX = Regex("""^第\s*(\d+(?:\.\d+)?)\s*[话話]""")

/**
 * 从章节名提取「话数」；取不到返回 null。
 *
 * 常见命名形态：
 *  - 纯数字编号："000" / "012" / "2.2"（小数话）；
 *  - 编号开头带标题："286 与史莱姆..." / "000 序章"；
 *  - 带前缀形态："第286话"。
 *
 * "第1卷" / "贺图" / "番外篇" / 空串一律 null——卷和番外不是"缺的话"，
 * 硬凑进编号链只会误报。
 */
internal fun chapterNumberOf(name: String): Double? {
    val s = name.trim()
    LEADING_NUMBER_REGEX.find(s)?.let { m ->
        m.groupValues[1].toDoubleOrNull()?.let { return it }
    }
    return PREFIXED_CHAPTER_REGEX.find(s)
        ?.groupValues?.get(1)?.toDoubleOrNull()
}

/**
 * 给章节列表插入缺失提示行。传入**显示顺序**的列表即可——正序倒序都正确
 * （倒序时同一对空档章节是「大的在前」，用绝对值判定，文案恒按升序描述）。
 *
 * 判定规则：
 *  1. 只比较**相邻的两个能提取到编号的章节**；中间夹的非编号章节（卷/贺图/番外）
 *     跳过——它们不占编号，不该打断编号链（[286, 贺图, 290] 依然提示缺 287-289）。
 *  2. 编号差 >1 即有缺失。缺失的整数区间 = [floor(较小)+1, ceil(较大)-1]：
 *     整数场景精确（286→290 得 287-289，共 3 话）；小数话场景只报区间内的整数
 *     （2.2→4 得 3）。
 *  3. 区间为空（纯小数跳变、中间没有整数）不提示——说不出缺了哪几话就不编。
 */
internal fun chapterRows(chapters: List<SourceChapter>): List<ChapterRow> {
    val rows = ArrayList<ChapterRow>(chapters.size)
    // CONSTRAINT: 部分源站章节按页/分组呈局部倒序或交错排列；先收集全表已存在的话数，
    // 仅对整张章节表里确实不存在的整数话数生成缺话提示，避免非单调排序边界误报缺话。
    val presentIntegers = HashSet<Int>(chapters.size)
    for (ch in chapters) {
        val n = chapterNumberOf(ch.name) ?: continue
        val rounded = kotlin.math.round(n)
        if (abs(n - rounded) <= GAP_EPS) {
            presentIntegers.add(rounded.toInt())
        }
    }
    var prevNumbered: SourceChapter? = null
    var prevNumber = 0.0
    for (ch in chapters) {
        val number = chapterNumberOf(ch.name)
        if (number == null) {
            rows += ChapterRow.Item(ch) // 非编号章节照常显示，只是不参与判定
            continue
        }
        val prev = prevNumbered
        if (prev != null && abs(number - prevNumber) > 1.0 + GAP_EPS) {
            val lo = minOf(prevNumber, number)
            val hi = maxOf(prevNumber, number)
            val from = floor(lo).toInt() + 1
            val to = ceil(hi).toInt() - 1
            if (from <= to) {
                var runStart: Int? = null
                var runEnd = 0
                for (n in from..to) {
                    if (n !in presentIntegers) {
                        if (runStart == null) runStart = n
                        runEnd = n
                    } else if (runStart != null) {
                        rows += ChapterRow.Gap(
                            prevId = prev.id,
                            nextId = ch.id,
                            text = if (runStart == runEnd) "此处缺失 $runStart（共 1 话）"
                            else "此处缺失 $runStart-$runEnd（共 ${runEnd - runStart + 1} 话）",
                            keySuffix = "$runStart",
                        )
                        runStart = null
                    }
                }
                if (runStart != null) {
                    rows += ChapterRow.Gap(
                        prevId = prev.id,
                        nextId = ch.id,
                        text = if (runStart == runEnd) "此处缺失 $runStart（共 1 话）"
                        else "此处缺失 $runStart-$runEnd（共 ${runEnd - runStart + 1} 话）",
                    )
                }
            }
        }
        rows += ChapterRow.Item(ch)
        prevNumbered = ch
        prevNumber = number
    }
    return rows
}

/**
 * 章节（显示序下标）→ 行下标。插了提示行后两者不再相等：
 * 提示行前的章节行下标不变，之后的整体后移。
 * [chapterDisplayIndex] < 0（无进度）或越界返回 -1，调用方跳过定位。
 */
internal fun rowIndexOfChapter(rows: List<ChapterRow>, chapterDisplayIndex: Int): Int {
    if (chapterDisplayIndex < 0) return -1
    var seen = -1
    rows.forEachIndexed { i, row ->
        if (row is ChapterRow.Item && ++seen == chapterDisplayIndex) return i
    }
    return -1
}
