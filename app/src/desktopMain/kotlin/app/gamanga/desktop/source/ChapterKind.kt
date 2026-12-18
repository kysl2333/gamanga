package app.gamanga.desktop.source

/**
 * 章节「属于哪一套编号体系」。
 *
 * 真实反馈：「有些源会分话和卷，结果话和卷都在一起了」——
 * 同一本书里「话」和「卷（单行本）」是两套独立的编号，旧实现只取章节名排序，
 * 于是 `01(52页) / 01(192页) / 02(26页) / 02(192页)…` 交错排成一条链，
 * 详情页看上去就是一堆重复编号，用户分不清点哪个。
 *
 * 判定分三层，**能用上一层的绝不看下一层**（越靠前越准）：
 *  1. 源结构自带类型：Komiic 的 `type`（`chapter` / `book`）；拷贝漫画的 `groups` 分组名。
 *  2. 章节名里的显式标记：`第3卷` / `Vol.3` / `第12話` / `番外篇`。
 *  3. 数据自证据（见 [resolveChapterKinds]）：同一编号出现多次且页数量级差一倍以上。
 */
enum class ChapterKind {
    /** 一话（连载话）。 */
    CHAPTER,

    /** 一卷 / 单行本。 */
    VOLUME,

    /** 番外 / 特别篇 / 贺图 / 附录 —— 不占话号，也不属于卷。 */
    EXTRA,

    /** 名字和结构都给不出证据。**不猜**，显示时按「话」处理。 */
    UNKNOWN,
}

/**
 * 章节类型 [ChapterKind] 的判定来源。
 *
 * CONSTRAINT: 仅 [INFERRED]（含纯数字标题默认归话）与 [UNKNOWN] 允许被页数启发式提档为卷；
 * [EXPLICIT]（源明确声明）与 [TITLE]（标题带明确单位/关键词）不得被启发式改写，可作为页数参考数据。
 */
enum class ChapterKindSource {
    /** 尚未判定（通常与 [ChapterKind.UNKNOWN] 搭配）。 */
    UNKNOWN,

    /** 源结构明确声明（如服务端 `type` 字段、单行本分组或自建库卷结构）。 */
    EXPLICIT,

    /** 由章节标题中的显式单位/关键词匹配得出（不含纯数字）。 */
    TITLE,

    /** 由纯数字标题默认归话或页数启发式推断得出。 */
    INFERRED,
}

/** 章节类型与判定来源的组合值。 */
data class ChapterKindClassification(
    val kind: ChapterKind,
    val source: ChapterKindSource,
)

/**
 * 显示顺序权重：卷 → 话 → 其它（番外 / 无编号附录 / 未判定）。
 *
 * 番外不占编号，必须和「无编号附录」同档，否则会插到有编号的话前面
 * （CopymangaSourceTest 里 `第1卷/序幕/开幕/终幕/番外` 的顺序就靠这条）。
 */
fun ChapterKind.sortRank(): Int = when (this) {
    ChapterKind.VOLUME -> 0
    ChapterKind.CHAPTER -> 1
    ChapterKind.EXTRA, ChapterKind.UNKNOWN -> 2
}

/** 番外类标记：先于卷/话判定，避免「特别篇」被算进卷里。 */
private val ExtraMark = Regex(
    "番外|特別篇|特别篇|番外篇|外传|外傳|贺图|賀圖|附录|附錄|后记|後記|短篇|休刊|休載|公告|特典|彩蛋|小剧场|小劇場|(?<![a-z0-9])(?:sp|extra|special|omake)(?![a-z])",
    RegexOption.IGNORE_CASE,
)

/** 卷标记：`第3卷` / `3卷` / `卷三` / `上卷` / `Vol.3` / `Book 3` / `v02` / `单行本` / `完全版`。 */
private val VolumeMark = Regex(
    "(?:第\\s*[0-9一二三四五六七八九十百零〇两兩]+\\s*[卷冊册])" +
        "|(?:[0-9]+\\s*[卷冊册])" +
        "|(?:[卷冊册]\\s*[0-9一二三四五六七八九十百零〇两兩]+)" +
        "|(?:(?:^|[\\s_\\-\\[【(（])[上中下终終前后前後全]\\s*[卷冊册])" +
        "|(?:全[一1]\\s*[卷冊册])" +
        "|(?:(?<![a-z0-9])(?:vol(?:ume)?|book|tome)\\.?\\s*[0-9]+(?:\\.[0-9]+)?)" +
        "|(?:(?:^|[\\s_\\-\\[【(（])v\\.?\\s*[0-9]+(?:\\.[0-9]+)?(?=$|[\\s_\\-\\]】)）]))" +
        "|(?:单行本|單行本|合订本|合訂本|完全版|文库版|文庫版|爱藏版|愛藏版|精装版|精裝版)",
    RegexOption.IGNORE_CASE,
)

/** 明确「卷单位」标记（排除仅用于版本修饰的 `v2` / `完全版`）。 */
private val ExplicitVolumeUnitMark = Regex(
    "(?:[卷冊册])" +
        "|(?:(?<![a-z0-9])(?:vol(?:ume)?|book|tome)\\.?\\s*[0-9]+(?:\\.[0-9]+)?)",
    RegexOption.IGNORE_CASE,
)

/** 明确「话单位」标记（不含纯数字，用于防止 `第12话 v2`、`完全版 第1话` 被版本号误判成卷）。 */
private val ExplicitChapterUnitMark = Regex(
    "(?:[0-9]+(?:\\.[0-9]+)?\\s*[话話回章])" +
        "|(?:第\\s*[0-9一二三四五六七八九十百零〇两兩]+(?:\\.[0-9]+)?\\s*[话話回章])" +
        "|(?:(?<![a-z0-9])(?:ch(?:apter)?|ep(?:isode)?)\\.?\\s*[0-9]+(?:\\.[0-9]+)?)",
    RegexOption.IGNORE_CASE,
)

/** 话标记：`第12話` / `12回` / `Ch.5` / `Ep.3` / 纯数字（Komiic 的 serial `"012"`）。 */
private val ChapterMark = Regex(
    "(?:[0-9]+(?:\\.[0-9]+)?\\s*[话話回章])" +
        "|(?:第\\s*[0-9一二三四五六七八九十百零〇两兩]+(?:\\.[0-9]+)?\\s*[话話回章])" +
        "|(?:(?<![a-z0-9])(?:ch(?:apter)?|ep(?:isode)?)\\.?\\s*[0-9]+(?:\\.[0-9]+)?)" +
        "|(?:^[0-9]+(?:\\.[0-9]+)?$)",
    RegexOption.IGNORE_CASE,
)

private val NumberOnly = Regex("""^[0-9]+(?:\.[0-9]+)?$""")

/**
 * 只看章节名判类型并附带判定来源。**纯函数**，不做跨章节推断。
 *
 * 纯数字名字（`"01"` / `"012"`）归为 `(CHAPTER, INFERRED)`，保留给 [resolveChapterKinds]
 * 在存在成对页数证据时提档为卷；带明确单位/关键词的标题归为 `TITLE`，不被启发式覆盖。
 */
fun chapterKindWithSourceOf(name: String): ChapterKindClassification {
    val s = name.trim()
    if (s.isEmpty()) return ChapterKindClassification(ChapterKind.UNKNOWN, ChapterKindSource.UNKNOWN)
    if (ExtraMark.containsMatchIn(s)) return ChapterKindClassification(ChapterKind.EXTRA, ChapterKindSource.TITLE)
    if (ExplicitChapterUnitMark.containsMatchIn(s) && !ExplicitVolumeUnitMark.containsMatchIn(s)) {
        return ChapterKindClassification(ChapterKind.CHAPTER, ChapterKindSource.TITLE)
    }
    if (VolumeMark.containsMatchIn(s)) return ChapterKindClassification(ChapterKind.VOLUME, ChapterKindSource.TITLE)
    if (ExplicitChapterUnitMark.containsMatchIn(s)) {
        return ChapterKindClassification(ChapterKind.CHAPTER, ChapterKindSource.TITLE)
    }
    if (NumberOnly.matches(s)) {
        return ChapterKindClassification(ChapterKind.CHAPTER, ChapterKindSource.INFERRED)
    }
    if (ChapterMark.containsMatchIn(s)) {
        return ChapterKindClassification(ChapterKind.CHAPTER, ChapterKindSource.TITLE)
    }
    return ChapterKindClassification(ChapterKind.UNKNOWN, ChapterKindSource.UNKNOWN)
}

/**
 * 只看章节名判类型。**纯函数**，不做跨章节推断。
 *
 * 纯数字名字（`"01"` / `"012"`）默认按「话」——Komiic 的卷靠 `type` 字段纠正，
 * 没有类型的源交给 [resolveChapterKinds] 的结构证据纠正。
 */
fun chapterKindOf(name: String): ChapterKind = chapterKindWithSourceOf(name).kind

/** 名字里除了数字什么都没有（Komiic 的 `"01"` / `"012"`）——这种最需要结构证据。 */
private fun isNumberOnly(name: String): Boolean = NumberOnly.matches(name.trim())

/** 章节名里的第一个编号（话号或卷号）；取不到返回 null。 */
internal fun chapterNumberOrNull(name: String): Double? {
    Regex("""[0-9]+(?:\.[0-9]+)?""").find(name)?.value?.toDoubleOrNull()?.let { return it }
    val token = Regex("""第\s*([零〇一二三四五六七八九十百千万两兩]+)\s*[卷冊册话話回章前]""")
        .find(name)?.groupValues?.get(1)
        ?: Regex("""[卷冊册话話回章]\s*([零〇一二三四五六七八九十百千万两兩]+)""")
            .find(name)?.groupValues?.get(1)
        ?: return null
    return chineseNumber(token)?.toDouble()
}

/** 中文数字 → 数值（"一百二十三" → 123）。取不到返回 null。 */
internal fun chineseNumber(token: String): Int? {
    val digits = mapOf('零' to 0, '〇' to 0, '一' to 1, '二' to 2, '两' to 2, '兩' to 2,
        '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
    val units = mapOf('十' to 10, '百' to 100, '千' to 1000)
    var total = 0
    var section = 0
    var number = 0
    var seen = false
    for (c in token) {
        when {
            c in digits -> { number = number * 10 + digits.getValue(c); seen = true }
            c in units -> {
                section += (if (number == 0) 1 else number) * units.getValue(c)
                number = 0
                seen = true
            }
            c == '万' -> {
                total += (section + number) * 10_000
                section = 0
                number = 0
                seen = true
            }
        }
    }
    return if (seen) total + section + number else null
}

/** 判定卷时要求的页数比：大的是小的两倍以上，才敢说「这是卷不是话」。 */
private const val VOLUME_PAGE_RATIO = 2.0

/** 卷的页数下限：一话通常几十页，短于这个不可能是整卷。 */
private const val VOLUME_MIN_PAGES = 80

/**
 * 补全 [SourceChapter.kind]：源里已经给出确定类型的原样保留，剩下的按
 * 「名字标记 → 数据自证据」依次推断。
 *
 * 数据自证据（最通用的一层，不依赖任何源的特有字段）：
 * 同一本书里**同一个编号出现多次**、且其中一条的页数是另一条的 **2 倍以上**
 * （多的一方还 ≥ 80 页），那么页数大的那条是**卷**、小的是**话**。
 * 典型就是 Komiic 的卷与话同号：`01(52页)` 与 `01(192页)`。
 *
 * 为什么不用「页数中位数二分」这类更强的手段：会把页数偏厚的连载话误判成卷，
 * 误判的代价（读者点进「卷」发现只有一话）比漏判更大，所以只认**成对重复编号**这种硬证据。
 */
fun resolveChapterKinds(chapters: List<SourceChapter>): List<SourceChapter> {
    if (chapters.isEmpty()) return chapters
    // 第一层：未判定项按标题解析（区分 TITLE 与纯数字 INFERRED）；
    // 调用方已给定具体 kind 但未写明来源时默认视为 EXPLICIT，防止源显式声明被后续启发式改写。
    var list = chapters.map { ch ->
        when {
            ch.kind == ChapterKind.UNKNOWN -> {
                val parsed = chapterKindWithSourceOf(ch.name)
                ch.copy(kind = parsed.kind, kindSource = parsed.source)
            }
            ch.kindSource == ChapterKindSource.UNKNOWN -> {
                ch.copy(kindSource = ChapterKindSource.EXPLICIT)
            }
            else -> ch
        }
    }

    // 第二层：成对重复编号 + 页数量级差。
    // CONSTRAINT: 仅允许改写 UNKNOWN 或纯数字 INFERRED 话；源明确声明（EXPLICIT）与标题显式单位（TITLE）只作为页数参考，绝不覆盖。
    val modifiable = list.indices.filterTo(HashSet()) { i ->
        val ch = list[i]
        ch.kind == ChapterKind.UNKNOWN ||
            (ch.kind == ChapterKind.CHAPTER && ch.kindSource == ChapterKindSource.INFERRED && isNumberOnly(ch.name))
    }
    if (modifiable.isEmpty()) return list

    val pairingPool = list.indices.filter { i ->
        i in modifiable ||
            (list[i].kind == ChapterKind.CHAPTER &&
                (list[i].kindSource == ChapterKindSource.EXPLICIT || list[i].kindSource == ChapterKindSource.TITLE))
    }
    if (pairingPool.size < 2) return list

    val byNumber = LinkedHashMap<Double, MutableList<Int>>()
    for (i in pairingPool) {
        val n = chapterNumberOrNull(list[i].name) ?: continue
        byNumber.getOrPut(n) { mutableListOf() } += i
    }
    val promote = mutableSetOf<Int>()
    for ((_, idxs) in byNumber) {
        if (idxs.size < 2) continue
        if (idxs.none { it in modifiable }) continue
        val maxPages = idxs.maxOf { list[it].pageCount }
        val minPages = idxs.map { list[it].pageCount }.filter { it > 0 }.minOrNull() ?: continue
        if (maxPages < VOLUME_MIN_PAGES) continue
        if (maxPages < minPages * VOLUME_PAGE_RATIO) continue
        // 仅当页数最大项本身属于可改写候选时才提档为卷，避免覆盖源明确标为「话」的长话
        val topIdx = idxs.maxBy { list[it].pageCount }
        if (topIdx in modifiable) {
            promote += topIdx
        }
    }
    if (promote.isEmpty()) return list
    // 基于成对重复编号与显式话页数中位数确立的基线，把同书里未配对的纯数字高页数候选一并升格。
    val pairedMaxChPages = byNumber.values
        .filter { it.size >= 2 }
        .flatMap { idxs -> idxs.filter { it !in promote } }
        .map { list[it].pageCount }
        .filter { it > 0 }
        .maxOrNull() ?: 0
    val explicitChPages = list
        .filter { it.kind == ChapterKind.CHAPTER && it.kindSource == ChapterKindSource.EXPLICIT && it.pageCount > 0 }
        .map { it.pageCount }
        .sorted()
    val explicitChMedian = if (explicitChPages.isEmpty()) 0 else explicitChPages[explicitChPages.size / 2]
    val referenceChPages = maxOf(pairedMaxChPages, explicitChMedian)
    val promotedMinVolPages = promote.minOf { list[it].pageCount }
    if (referenceChPages > 0 && promotedMinVolPages >= VOLUME_MIN_PAGES &&
        promotedMinVolPages >= referenceChPages * VOLUME_PAGE_RATIO
    ) {
        val threshold = maxOf(
            VOLUME_MIN_PAGES,
            (referenceChPages * VOLUME_PAGE_RATIO).toInt(),
            (promotedMinVolPages * 0.7).toInt(),
        )
        for (i in modifiable) {
            if (i !in promote && isNumberOnly(list[i].name) && list[i].pageCount >= threshold) {
                promote += i
            }
        }
    }
    list = list.mapIndexed { i, ch ->
        when {
            i in promote -> ch.copy(kind = ChapterKind.VOLUME, kindSource = ChapterKindSource.INFERRED)
            ch.kind == ChapterKind.UNKNOWN -> ch.copy(kind = ChapterKind.CHAPTER, kindSource = ChapterKindSource.INFERRED)
            else -> ch
        }
    }
    return list
}
