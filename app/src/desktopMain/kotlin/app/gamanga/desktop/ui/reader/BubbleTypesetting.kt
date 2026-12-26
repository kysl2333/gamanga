package app.gamanga.desktop.ui.reader

import app.gamanga.desktop.core.translate.TranslateTargetLang
import app.gamanga.desktop.core.translate.TranslateTextDirection
import kotlin.math.ceil

internal enum class VerticalTokenKind {
    /** 常规直立字符（含已映射的竖排标点）。 */
    UPRIGHT,
    /** 句号、顿号、逗号：竖排偏右上角排版。 */
    CORNER_PUNCT,
    /** 纵中横（!?、!!、?! 或 1~2 位数字）：在单列宽内横排居中。 */
    TATE_CHU_YOKO,
    /** 较长 ASCII/拉丁连续串：顺时针旋转 90° 沿纵轴排列。 */
    ROTATED_RUN,
}

internal data class VerticalToken(
    val text: String,
    val kind: VerticalTokenKind,
    val verticalCells: Float,
)

internal data class VerticalBubbleLayout(
    val fontSizeSp: Float,
    val columns: List<List<VerticalToken>>,
)

/**
 * 判断气泡是否采用竖排（右到左列）：
 * - [TranslateTextDirection.VERTICAL] 强制竖排，[TranslateTextDirection.HORIZONTAL] 强制横排；
 * - [TranslateTextDirection.AUTO] 仅对包含中日文字符（或目标语言为中日文且非纯拉丁文）的气泡启用，
 *   纵长或方正气泡（高/宽 >= 1.15，或 >= 1.0 且含 2 字以上）走竖排，扁宽旁白框走横排。
 */
internal fun shouldUseVerticalLayout(
    direction: TranslateTextDirection,
    targetLang: TranslateTargetLang,
    text: String,
    boxWidthPx: Float,
    boxHeightPx: Float,
): Boolean = when (direction) {
    TranslateTextDirection.HORIZONTAL -> false
    TranslateTextDirection.VERTICAL -> true
    TranslateTextDirection.AUTO -> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            false
        } else {
            val cjkCount = trimmed.count(::isCjkChar)
            val latinCount = trimmed.count { it in 'A'..'Z' || it in 'a'..'z' }
            val isCjkTarget = targetLang != TranslateTargetLang.EN
            val allowVertical = cjkCount > 0 || (isCjkTarget && latinCount == 0)
            if (!allowVertical) {
                false
            } else {
                val aspect = boxHeightPx / boxWidthPx.coerceAtLeast(1f)
                when {
                    aspect >= 1.15f -> true
                    aspect <= 0.85f -> false
                    else -> aspect >= 1.0f && trimmed.length >= 2
                }
            }
        }
    }
}

private fun isCjkChar(ch: Char): Boolean {
    val code = ch.code
    return code in 0x4E00..0x9FFF ||
        code in 0x3400..0x4DBF ||
        code in 0x3040..0x309F ||
        code in 0x30A0..0x30FF ||
        code in 0xFF00..0xFFEF ||
        code in 0x3000..0x303F
}

/** 竖排专用标点字形映射（Unicode Presentation Forms for Vertical）。 */
internal fun mapVerticalPunctuation(ch: Char): Char = when (ch) {
    '「' -> '﹁'
    '」' -> '﹂'
    '『' -> '﹃'
    '』' -> '﹄'
    '（', '(' -> '︵'
    '）', ')' -> '︶'
    '【', '[' -> '︻'
    '】', ']' -> '︼'
    '《' -> '︽'
    '》' -> '︾'
    '〈' -> '︿'
    '〉' -> '﹀'
    '〔' -> '︹'
    '〕' -> '︺'
    '“' -> '﹁'
    '”' -> '﹂'
    '‘' -> '﹃'
    '’' -> '﹄'
    '—', '─', '―' -> '︱'
    '…' -> '︙'
    '～', '~' -> '︴'
    '：', ':' -> '︰'
    '；', ';' -> '︔'
    else -> ch
}

private fun isCornerPunct(ch: Char): Boolean = ch == '。' || ch == '、' || ch == '，'

private fun isAvoidColumnHead(token: VerticalToken): Boolean {
    if (token.kind == VerticalTokenKind.CORNER_PUNCT) return true
    if (token.text.length == 1) {
        val c = token.text[0]
        return c in "﹂﹄︶︼︾﹀︺！？!?,.;:︰︔"
    }
    return false
}

private fun normalizeBangQuestion(ch: Char): Char? = when (ch) {
    '!', '！' -> '!'
    '?', '？' -> '?'
    else -> null
}

private fun isAsciiWordOrDigit(ch: Char): Boolean =
    ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9'

/** 将单段译文切分为竖排排版单元（含竖排标点映射、右上角句逗号、纵中横、90° 旋转西文）。 */
internal fun tokenizeVerticalParagraph(paragraph: String): List<VerticalToken> {
    if (paragraph.isEmpty()) return emptyList()
    val out = ArrayList<VerticalToken>(paragraph.length)
    var i = 0
    val n = paragraph.length
    while (i < n) {
        val ch = paragraph[i]
        if (ch == '\r') {
            i++
            continue
        }
        if (ch == ' ' || ch == '\t') {
            if (out.isNotEmpty() && out.last().kind == VerticalTokenKind.UPRIGHT && out.last().text != " ") {
                out.add(VerticalToken(" ", VerticalTokenKind.UPRIGHT, 0.35f))
            }
            i++
            continue
        }
        // 连续省略号折叠为竖排省略号
        if (ch == '…') {
            var end = i + 1
            while (end < n && paragraph[end] == '…') end++
            val count = end - i
            repeat(if (count >= 2) 2 else 1) {
                out.add(VerticalToken("︙", VerticalTokenKind.UPRIGHT, 1.0f))
            }
            i = end
            continue
        }
        if (ch == '.' && i + 2 < n && paragraph[i + 1] == '.' && paragraph[i + 2] == '.') {
            var end = i + 3
            while (end < n && paragraph[end] == '.') end++
            val groups = ((end - i) / 3).coerceIn(1, 2)
            repeat(groups) {
                out.add(VerticalToken("︙", VerticalTokenKind.UPRIGHT, 1.0f))
            }
            i = end
            continue
        }
        // 破折号 —— 合并为两格竖线
        if (ch == '—' || ch == '─') {
            out.add(VerticalToken("︱", VerticalTokenKind.UPRIGHT, 1.0f))
            i++
            continue
        }
        // 纵中横感叹/问号组合：!? / ?! / !! / ??
        val bq0 = normalizeBangQuestion(ch)
        if (bq0 != null && i + 1 < n) {
            val bq1 = normalizeBangQuestion(paragraph[i + 1])
            if (bq1 != null) {
                out.add(VerticalToken("$bq0$bq1", VerticalTokenKind.TATE_CHU_YOKO, 1.0f))
                i += 2
                continue
            }
        }
        // 独立 1~2 位数字 → 纵中横；更长数字或字母串 → 90° 旋转
        if (isAsciiWordOrDigit(ch)) {
            var end = i + 1
            while (end < n && (isAsciiWordOrDigit(paragraph[end]) || paragraph[end] in "._-%/+")) {
                end++
            }
            val run = paragraph.substring(i, end)
            if (run.length in 1..2 && run.all { it in '0'..'9' }) {
                out.add(VerticalToken(run, VerticalTokenKind.TATE_CHU_YOKO, 1.0f))
            } else if (run.length == 1) {
                out.add(VerticalToken(run, VerticalTokenKind.UPRIGHT, 0.9f))
            } else {
                val cells = (run.length * 0.58f).coerceAtLeast(1.1f)
                out.add(VerticalToken(run, VerticalTokenKind.ROTATED_RUN, cells))
            }
            i = end
            continue
        }
        if (isCornerPunct(ch)) {
            out.add(VerticalToken(ch.toString(), VerticalTokenKind.CORNER_PUNCT, 0.85f))
            i++
            continue
        }
        // CONSTRAINT: 按 Unicode codePoint 切分（并保留紧随的变体选择符/组合附标），防止 Emoji 与 CJK 扩展汉字被劈成半个 UTF-16 代理项。
        val cp = Character.codePointAt(paragraph, i)
        val cpLen = Character.charCount(cp)
        var end = i + cpLen
        while (end < n) {
            val nextCp = Character.codePointAt(paragraph, end)
            val nextType = Character.getType(nextCp)
            val isJoinOrMark = nextCp == 0xFE0E || nextCp == 0xFE0F ||
                nextType == Character.NON_SPACING_MARK.toInt() ||
                nextType == Character.ENCLOSING_MARK.toInt()
            if (!isJoinOrMark) break
            end += Character.charCount(nextCp)
        }
        if (end == i + 1) {
            val mapped = mapVerticalPunctuation(ch)
            out.add(VerticalToken(mapped.toString(), VerticalTokenKind.UPRIGHT, 1.0f))
        } else {
            out.add(VerticalToken(paragraph.substring(i, end), VerticalTokenKind.UPRIGHT, 1.0f))
        }
        i = end
    }
    return out
}

private const val MIN_BUBBLE_FONT_SP = 8.5f
private const val MAX_BUBBLE_FONT_SP = 96f

/**
 * 根据气泡当前渲染尺寸计算自适应字号上限，确保画布放大时译文字号同步按比例放大而不锁死在 19sp。
 */
internal fun maxAdaptiveBubbleFontSp(usableW: Float, usableH: Float): Float {
    val minDim = minOf(usableW, usableH).coerceAtLeast(14f)
    return (minDim * 0.42f).coerceIn(19f, MAX_BUBBLE_FONT_SP)
}

private fun packVerticalColumns(
    paragraphs: List<List<VerticalToken>>,
    sp: Float,
    usableH: Float,
): List<List<VerticalToken>> {
    val cellPitch = sp * 1.12f
    val maxCellsPerCol = (usableH / cellPitch).coerceAtLeast(1.0f)
    val cols = ArrayList<List<VerticalToken>>()
    paragraphs.forEach { para ->
        var cur = ArrayList<VerticalToken>()
        var usedCells = 0f
        para.forEach { tok ->
            val fits = usedCells + tok.verticalCells <= maxCellsPerCol
            val allowKinsokuOverflow = isAvoidColumnHead(tok) &&
                cur.isNotEmpty() &&
                usedCells + tok.verticalCells <= maxCellsPerCol * 1.15f
            if (cur.isEmpty() || fits || allowKinsokuOverflow) {
                cur.add(tok)
                usedCells += tok.verticalCells
            } else {
                cols.add(cur)
                cur = ArrayList<VerticalToken>().apply { add(tok) }
                usedCells = tok.verticalCells
            }
        }
        if (cur.isNotEmpty()) cols.add(cur)
    }
    return cols
}

/**
 * 在气泡安全区内二分搜索最大不裁切字号并生成竖排列（第 0 列为最右列，逐列向左推进）。
 */
internal fun layoutVerticalBubble(
    text: String,
    usableW: Float,
    usableH: Float,
): VerticalBubbleLayout {
    val paragraphs = text.split('\n')
        .map { tokenizeVerticalParagraph(it.trim()) }
        .filter { it.isNotEmpty() }
        .ifEmpty { listOf(listOf(VerticalToken(" ", VerticalTokenKind.UPRIGHT, 1.0f))) }

    val maxSp = maxAdaptiveBubbleFontSp(usableW, usableH)
    var lo = MIN_BUBBLE_FONT_SP
    var hi = maxSp
    var bestSp = MIN_BUBBLE_FONT_SP
    var bestCols = packVerticalColumns(paragraphs, MIN_BUBBLE_FONT_SP, usableH)
    if (bestCols.size * MIN_BUBBLE_FONT_SP * 1.28f > usableW) {
        return VerticalBubbleLayout(fontSizeSp = MIN_BUBBLE_FONT_SP, columns = bestCols)
    }
    repeat(12) {
        val mid = (lo + hi) * 0.5f
        val cols = packVerticalColumns(paragraphs, mid, usableH)
        val neededW = cols.size * mid * 1.28f
        if (neededW <= usableW) {
            bestSp = mid
            bestCols = cols
            lo = mid
        } else {
            hi = mid
        }
    }
    return VerticalBubbleLayout(fontSizeSp = bestSp, columns = bestCols)
}

/** 按气泡可用宽高与折行行数二分估算横排最大不裁切字号，兼顾显式换行、中英混排宽度与页面缩放。 */
internal fun fitHorizontalBubbleFontSp(text: String, usableW: Float, usableH: Float): Float {
    val paragraphs = text.split('\n').ifEmpty { listOf(" ") }
    fun fits(sp: Float): Boolean {
        val lineUnits = (usableW / (sp * 1.04f)).coerceAtLeast(1f)
        var lines = 0
        paragraphs.forEach { para ->
            if (para.isEmpty()) {
                lines += 1
            } else {
                var units = 0f
                para.forEach { ch ->
                    units += if (ch.code < 0x80) 0.56f else 1.0f
                }
                lines += ceil(units / lineUnits).toInt().coerceAtLeast(1)
            }
        }
        return lines * sp * 1.24f <= usableH
    }
    if (!fits(MIN_BUBBLE_FONT_SP)) return MIN_BUBBLE_FONT_SP
    var lo = MIN_BUBBLE_FONT_SP
    var hi = maxAdaptiveBubbleFontSp(usableW, usableH)
    var bestSp = MIN_BUBBLE_FONT_SP
    repeat(12) {
        val mid = (lo + hi) * 0.5f
        if (fits(mid)) {
            bestSp = mid
            lo = mid
        } else {
            hi = mid
        }
    }
    return bestSp
}

/**
 * 按阅读主次顺序排列待翻译页：当前主视觉页（[currentPage]）严格排第一，其余可见页按升序紧随其后。
 */
internal fun orderTranslatePagesByPriority(visiblePages: List<Int>, currentPage: Int): List<Int> {
    if (visiblePages.size <= 1) return visiblePages
    val distinct = visiblePages.distinct().sorted()
    if (currentPage !in distinct) return distinct
    return listOf(currentPage) + distinct.filter { it != currentPage }
}
