package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppLog
import java.util.concurrent.atomic.AtomicLong

/**
 * 预编译的中文/拼音搜索查询对象。
 *
 * CONSTRAINT: 批量过滤前通过 [ZhSearch.compile] 一次性完成归一化、分词与拼音目标位掩码构建，
 * 避免随候选条目数重复分词与分配掩码数组。
 */
class CompiledZhQuery internal constructor(
    val rawQuery: String,
    internal val tokens: List<CompiledToken>,
) {
    internal class CompiledToken(
        val normWord: String,
        val pinyinTargetMasks: LongArray?,
    )

    val isEmpty: Boolean get() = tokens.isEmpty()

    fun matches(title: String, author: String? = null): Boolean {
        if (tokens.isEmpty()) return true
        val titleRep = ZhSearch.candidateRepOf(title)
        val authorRep = author?.takeIf { it.isNotBlank() }?.let(ZhSearch::candidateRepOf)
        for (i in tokens.indices) {
            val token = tokens[i]
            if (titleRep.normalizedLower.contains(token.normWord) ||
                (authorRep != null && authorRep.normalizedLower.contains(token.normWord))
            ) {
                continue
            }
            val targetMasks = token.pinyinTargetMasks
            if (targetMasks != null) {
                val matchedPinyin = ZhSearch.matchesPinyinTarget(titleRep, targetMasks) ||
                    (authorRep != null && ZhSearch.matchesPinyinTarget(authorRep, targetMasks))
                if (matchedPinyin) continue
            }
            return false
        }
        return true
    }
}

/**
 * 中文搜索归一化（简繁互转 + 拼音首字母）。
 *
 * 书架内搜索要做简繁互转，只命中一个字也要能搜到。
 *
 * ## 做法
 *
 * 把「书名」和「查询词」都过一遍 [normalize]（繁体 → 简体），再做包含匹配。
 * 这样两个方向都通：简体输入命中繁体书名、繁体输入命中简体书名。
 *
 * ## 另外支持「拼音首字母」
 *
 * 除了简繁转换，还要支持拼音首字母：敲 `g` 能找到「鬼灭之刃」，`zbwzq` 能找到「装备我最强」。
 *
 * 规则：查询词**全是字母**时，额外把书名转成拼音首字母串再 contains
 * （「鬼灭之刃」→ `gmzr`，所以敲 `g` 或 `gmz` 都能命中）。
 * 字典来自 `resources/zh/pinyin-initials.txt`（按行存储 `<汉字><去重首字母串>`，剔除非 BMP 字符），
 * 运行期编码为 64-bit 位掩码（bit 0..25 = a..z，bit 26..35 = 0..9），支持多音字、中英数字混排与英文首字母缩写。
 *
 * 字典是 OpenCC 的 `TSCharacters`（Apache-2.0）压成的单字表
 * （`resources/zh/ts-characters.txt`，3221 对，20KB；生成脚本 `tools/gen-zh-map.py`）。
 *
 * ## 为什么只做单字级
 *
 * 书名匹配只需要「这个字是不是同一个字」，不需要「台湾→臺灣」这类词级转换
 * （那要额外两张词表，收益极小）。单字表已经覆盖「海賊→海贼」「進擊→进击」这类实际场景。
 *
 * ## 为什么不用 `String.contains` 直接比
 *
 * 直接比只对**完全相同的字**成立。繁体书名里只要有一个字不同（`賊` vs `贼`），
 * 整条就匹配不上——这就是的「搜不到」。
 *
 * ## 失败降级
 *
 * 资源读不到（IDE 直接跑、资源没进 classpath）时映射表为空，
 * [normalize] 原样返回，退化成普通 `contains`——**功能变弱但不崩**。
 */
object ZhSearch {

    /** 繁体字 → 简体字。空表 = 资源缺失，退化成普通匹配。 */
    private val tradToSimp: Map<Char, Char> by lazy { load() }

    private data class PinyinTable(
        val masks: LongArray,
        val primary: CharArray,
    )

    private val pinyinTable: PinyinTable by lazy { loadPinyinTable() }

    /** 汉字 → 拼音首字母位掩码（bit 0..25 = a..z，bit 26..35 = 0..9）。空数组 = 资源缺失。 */
    private val hanziInitialsMask: LongArray get() = pinyinTable.masks

    internal data class CandidateCacheStats(
        val hits: Long,
        val misses: Long,
        val size: Int,
        val capacity: Int,
    )

    internal class CandidateTextRep(
        val raw: String,
        val normalizedLower: String,
    ) {
        @Volatile
        private var cachedFullMasks: LongArray? = null

        @Volatile
        private var cachedWordInitialMasks: LongArray? = null

        fun fullMasks(pinyinMasks: LongArray): LongArray {
            cachedFullMasks?.let { return it }
            val built = buildTextMasks(raw, pinyinMasks, wordInitialsOnly = false)
            cachedFullMasks = built
            return built
        }

        fun wordInitialMasks(pinyinMasks: LongArray): LongArray {
            cachedWordInitialMasks?.let { return it }
            val built = buildTextMasks(raw, pinyinMasks, wordInitialsOnly = true)
            cachedWordInitialMasks = built
            return built
        }
    }

    // CONSTRAINT: 候选文本归一化与拼音位掩码按有界 LRU 复用，防止大书架/实时输入持续重复分配且控制内存上限。
    private const val CANDIDATE_CACHE_MAX_ENTRIES = 2048
    private val EMPTY_LONG_ARRAY = LongArray(0)
    private val candidateCacheLock = Any()
    private val candidateCache = object : LinkedHashMap<String, CandidateTextRep>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CandidateTextRep>?): Boolean =
            size > CANDIDATE_CACHE_MAX_ENTRIES
    }
    private val candidateCacheHits = AtomicLong(0L)
    private val candidateCacheMisses = AtomicLong(0L)

    /** 是否成功加载了字典（设置页/测试可据此判断简繁搜索是否生效）。 */
    val hasDictionary: Boolean get() = tradToSimp.isNotEmpty()

    /**
     * 繁体 → 简体。
     *
     * 只替换字典里有的字，其余（简体、标点、字母、数字）原样保留，
     * 所以对已经是简体的文本是**幂等**的。
     */
    fun normalize(text: String): String {
        if (tradToSimp.isEmpty()) return text
        var changed = false
        val out = CharArray(text.length) { i ->
            val c = text[i]
            val mapped = tradToSimp[c]
            if (mapped != null) {
                changed = true
                mapped
            } else {
                c
            }
        }
        return if (changed) String(out) else text
    }

    /**
     * 书架搜索匹配。
     *
     * 规则（按「只命中一个字也能搜到」）：
     * 1. 两边都归一化成简体；
     * 2. 忽略大小写；
     * 3. 查询词按空格拆成多个词时，**每个词都要命中**（`AND`）——
     *    这样「海贼 王」能搜到「海贼王」，但「海贼 火影」不会误命中。
     * 4. 单个字也算命中（`contains` 天然支持）。
     */
    fun matches(title: String, query: String): Boolean = matches(title, null, query)

    /**
     * 预编译查询词：一次性完成归一化、按空格分词以及 ASCII 字母/数字词的拼音目标位掩码构建。
     * 批量过滤候选列表时优先复用返回对象，避免每条候选重复分词与分配。
     */
    fun compile(query: String): CompiledZhQuery {
        val q = query.trim()
        if (q.isEmpty()) return CompiledZhQuery(rawQuery = q, tokens = emptyList())
        val words = q.split(' ', '\u3000').filter { it.isNotBlank() }
        if (words.isEmpty()) return CompiledZhQuery(rawQuery = q, tokens = emptyList())
        val pinyinLoaded = hanziInitialsMask.isNotEmpty()
        val compiledTokens = ArrayList<CompiledZhQuery.CompiledToken>(words.size)
        for (word in words) {
            val normWord = normalize(word).lowercase()
            val targetMasks = if (pinyinLoaded && word.all(::isAsciiAlnum)) {
                val masks = LongArray(word.length) { i -> asciiAlnumMask(word[i]) }
                if (masks.any { it == 0L }) null else masks
            } else {
                null
            }
            compiledTokens.add(CompiledZhQuery.CompiledToken(normWord = normWord, pinyinTargetMasks = targetMasks))
        }
        return CompiledZhQuery(rawQuery = q, tokens = compiledTokens)
    }

    /**
     * 书架搜索匹配（支持标题 + 作者联合检索、简繁归一化、多音字拼音首字母与中英数字混排）。
     *
     * 规则：
     * 1. 查询词按空格拆成多个词时，**每个词都要命中**（`AND`），且每个词命中标题或作者任一即可；
     * 2. 每个词优先按简繁归一化后的忽略大小写 `contains` 匹配；
     * 3. 若词全由 ASCII 字母/数字组成，则额外尝试标题或作者的连续拼音首字母（含多音字与数字/字母原样保留）匹配。
     */
    fun matches(title: String, author: String?, query: String): Boolean =
        compile(query).matches(title, author)

    internal fun candidateRepOf(text: String): CandidateTextRep {
        synchronized(candidateCacheLock) {
            candidateCache[text]?.let {
                candidateCacheHits.incrementAndGet()
                return it
            }
        }
        val built = CandidateTextRep(
            raw = text,
            normalizedLower = normalize(text).lowercase(),
        )
        synchronized(candidateCacheLock) {
            candidateCache[text]?.let {
                candidateCacheHits.incrementAndGet()
                return it
            }
            candidateCacheMisses.incrementAndGet()
            candidateCache[text] = built
            return built
        }
    }

    internal fun matchesPinyinTarget(rep: CandidateTextRep, target: LongArray): Boolean {
        if (target.isEmpty() || rep.raw.isEmpty()) return false
        val pinyinMasks = hanziInitialsMask
        if (pinyinMasks.isEmpty()) return false
        return containsContiguousMasks(rep.fullMasks(pinyinMasks), target) ||
            containsContiguousMasks(rep.wordInitialMasks(pinyinMasks), target)
    }

    internal fun clearCandidateCacheForTest() {
        synchronized(candidateCacheLock) {
            candidateCache.clear()
            candidateCacheHits.set(0L)
            candidateCacheMisses.set(0L)
        }
    }

    internal fun candidateCacheStatsForTest(): CandidateCacheStats = synchronized(candidateCacheLock) {
        CandidateCacheStats(
            hits = candidateCacheHits.get(),
            misses = candidateCacheMisses.get(),
            size = candidateCache.size,
            capacity = CANDIDATE_CACHE_MAX_ENTRIES,
        )
    }

    private fun isAsciiAlnum(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'

    private fun asciiAlnumMask(c: Char): Long = when {
        c in 'a'..'z' -> 1L shl (c - 'a')
        c in 'A'..'Z' -> 1L shl (c - 'A')
        c in '0'..'9' -> 1L shl (26 + (c - '0'))
        else -> 0L
    }

    private fun charMask(c: Char, pinyinMasks: LongArray): Long = when {
        c in 'a'..'z' -> 1L shl (c - 'a')
        c in 'A'..'Z' -> 1L shl (c - 'A')
        c in '0'..'9' -> 1L shl (26 + (c - '0'))
        else -> if (pinyinMasks.isEmpty()) 0L else pinyinMasks[c.code]
    }

    private fun buildTextMasks(
        text: String,
        pinyinMasks: LongArray,
        wordInitialsOnly: Boolean,
    ): LongArray {
        if (text.isEmpty()) return EMPTY_LONG_ARRAY
        val buf = LongArray(text.length)
        var count = 0
        var prevAsciiLetter = false
        for (c in text) {
            val isAsciiLetter = c in 'a'..'z' || c in 'A'..'Z'
            if (wordInitialsOnly && isAsciiLetter && prevAsciiLetter) {
                continue
            }
            prevAsciiLetter = isAsciiLetter
            val m = charMask(c, pinyinMasks)
            if (m != 0L) buf[count++] = m
        }
        return when {
            count == 0 -> EMPTY_LONG_ARRAY
            count == buf.size -> buf
            else -> buf.copyOf(count)
        }
    }

    private fun containsContiguousMasks(textMasks: LongArray, target: LongArray): Boolean {
        if (textMasks.size < target.size) return false
        val limit = textMasks.size - target.size
        for (start in 0..limit) {
            var matched = true
            for (k in target.indices) {
                if ((textMasks[start + k] and target[k]) == 0L) {
                    matched = false
                    break
                }
            }
            if (matched) return true
        }
        return false
    }

    /**
     * 把一串文字转成「拼音首字母串」：汉字取常用首字母，字母数字原样保留，其余（标点/空格）跳过。
     *
     * 「鬼灭之刃 第1卷」→ `gmzr1`。
     */
    fun initialsOf(text: String): String {
        val primary = pinyinTable.primary
        if (primary.isEmpty()) return ""
        val out = StringBuilder(text.length)
        for (c in text) {
            when {
                c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' -> out.append(c.lowercaseChar())
                else -> {
                    val ch = primary[c.code]
                    if (ch != '\u0000') out.append(ch)
                }
            }
        }
        return out.toString()
    }

    private fun loadPinyinTable(): PinyinTable = runCatching {
        val stream = ZhSearchAnchor::class.java.classLoader
            ?.getResourceAsStream("zh/pinyin-initials.txt")
            ?: return@runCatching PinyinTable(LongArray(0), CharArray(0))
        val body = stream.use { it.readBytes().toString(Charsets.UTF_8) }
        val table = LongArray(65536)
        val primary = CharArray(65536)
        body.lineSequence().forEach { line ->
            if (line.length >= 2) {
                val ch = line[0]
                var mask = 0L
                var first = '\u0000'
                for (i in 1 until line.length) {
                    val letter = line[i]
                    if (letter in 'a'..'z') {
                        if (first == '\u0000') first = letter
                        mask = mask or (1L shl (letter - 'a'))
                    }
                }
                if (mask != 0L) {
                    table[ch.code] = table[ch.code] or mask
                    if (primary[ch.code] == '\u0000' && first != '\u0000') {
                        primary[ch.code] = first
                    }
                }
            }
        }
        PinyinTable(table, primary)
    }.onFailure {
        AppLog.w("UI", "拼音首字母表加载失败，拼音搜索关闭：${it.message}")
    }.getOrDefault(PinyinTable(LongArray(0), CharArray(0)))

    private fun load(): Map<Char, Char> = runCatching {
        val stream = ZhSearchAnchor::class.java.classLoader
            ?.getResourceAsStream("zh/ts-characters.txt")
            ?: return@runCatching emptyMap()
        val body = stream.use { it.readBytes().toString(Charsets.UTF_8) }
        // **按行解析，每行 `<繁体><简体>`**（修）。
        // 旧写法是「每 2 个 char 一对」的等距解析 —— 字典里只要混进一个非 BMP 字符
        // （扩展 B 区生僻字，Python 算 1 字符、Kotlin 的 String 占 2 个 char），
        // 后面全部错位，实测把「装」映射成了「裡」，简体搜索直接失效。
        // 现在按行切、只认长度正好 2 的行，非 BMP 行自然被跳过。
        buildMap {
            body.lineSequence().forEach { line ->
                if (line.length == 2 && line[0] != line[1]) put(line[0], line[1])
            }
        }
    }.onFailure {
        AppLog.w("UI", "简繁字典加载失败，书架搜索退化为普通匹配：${it.message}")
    }.getOrDefault(emptyMap())

    /** 只用来取 classloader 的锚点，不实例化。 */
    private object ZhSearchAnchor
}
