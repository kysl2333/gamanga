package app.gamanga.desktop.data

import java.nio.file.Path
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * 本地扫描忽略规则引擎（Glob 通配符 + `regex:` 正则 + NAS/OS 默认排除项）。
 *
 * 规则语法（每行一条，`#` 开头为空白/注释行）：
 * - Glob：`*`（单级路径任意字符）、`**`（跨目录递归匹配）、`?`（单个非分隔符字符）
 * - 正则：`regex:<pattern>`（限制最大长度 256，校验语法与灾难性回溯 ReDoS 模式）
 */
object ScanIgnoreRules {

    const val PREF_SCAN_IGNORE_RULES = "scan.ignoreRules"
    const val PREF_SCAN_IGNORE_DEFAULT_ENABLED = "scan.ignoreDefaultEnabled"
    private const val MAX_REGEX_LENGTH = 256

    val DEFAULT_PATTERNS: List<String> = listOf(
        "@eaDir",
        "#recycle",
        ".Trash*",
        "Thumbs.db",
        "desktop.ini",
        "*.part",
        "*.crdownload",
        "*.tmp",
    )

    data class RuleError(
        val lineNumber: Int,
        val rawLine: String,
        val message: String,
    )

    internal sealed interface MatcherRule {
        val matchFullPath: Boolean
        fun matches(target: String): Boolean
    }

    private class RegexMatcherRule(
        private val pattern: Pattern,
        override val matchFullPath: Boolean,
    ) : MatcherRule {
        override fun matches(target: String): Boolean = pattern.matcher(target).matches()
    }

    class CompiledRules internal constructor(
        private val rules: List<MatcherRule>,
        val errors: List<RuleError>,
        internal val isNativeFastPathCompatible: Boolean = false,
        internal val nativeSegmentGlobs: List<String> = emptyList(),
    ) {
        fun isIgnored(root: Path, candidate: Path): Boolean {
            if (rules.isEmpty()) return false
            val normRoot = root.toAbsolutePath().normalize()
            val normCandidate = candidate.toAbsolutePath().normalize()
            val rel = runCatching {
                if (normCandidate.startsWith(normRoot)) {
                    normRoot.relativize(normCandidate).toString().replace('\\', '/')
                } else {
                    normCandidate.fileName?.toString().orEmpty()
                }
            }.getOrDefault(normCandidate.fileName?.toString().orEmpty())

            if (rel.isEmpty()) return false
            val segments = rel.split('/').filter { it.isNotEmpty() }
            return rules.any { rule ->
                if (rule.matchFullPath) {
                    rule.matches(rel)
                } else {
                    segments.any { seg -> rule.matches(seg) }
                }
            }
        }
    }

    private val defaultOnly: CompiledRules by lazy {
        compile(rawRules = "", defaultEnabled = true)
    }

    fun defaultCompiled(): CompiledRules = defaultOnly

    fun fromRepository(repository: LibraryRepository): CompiledRules {
        val raw = repository.getPref(PREF_SCAN_IGNORE_RULES).orEmpty()
        val defaultEnabled = repository.getPref(PREF_SCAN_IGNORE_DEFAULT_ENABLED) != "0"
        return compile(rawRules = raw, defaultEnabled = defaultEnabled)
    }

    fun compile(rawRules: String, defaultEnabled: Boolean = true): CompiledRules {
        val matchers = mutableListOf<MatcherRule>()
        val errors = mutableListOf<RuleError>()
        val segmentGlobs = mutableListOf<String>()
        var nativeCompatible = true

        if (defaultEnabled) {
            DEFAULT_PATTERNS.forEach { pat ->
                compileGlob(pat)?.let {
                    matchers += it
                    if (pat.contains('/') || pat.contains("**") || pat.any { ch -> ch.code > 0x7F }) {
                        nativeCompatible = false
                    } else {
                        segmentGlobs += pat
                    }
                }
            }
        }

        rawRules.lineSequence().forEachIndexed { idx, raw ->
            val lineNo = idx + 1
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith('#')) return@forEachIndexed
            if (line.startsWith("regex:", ignoreCase = true)) {
                nativeCompatible = false
                val expr = line.substring(6).trim()
                val err = validateRegex(expr)
                if (err != null) {
                    errors += RuleError(lineNo, raw, err)
                } else {
                    val compiled = runCatching { Pattern.compile(expr) }.getOrNull()
                    if (compiled == null) {
                        errors += RuleError(lineNo, raw, "正则表达式编译失败")
                    } else {
                        matchers += RegexMatcherRule(
                            pattern = compiled,
                            matchFullPath = expr.contains('/'),
                        )
                    }
                }
            } else {
                val normGlob = line.replace('\\', '/').trimStart('/')
                val globRule = compileGlob(normGlob)
                if (globRule == null) {
                    errors += RuleError(lineNo, raw, "无效的通配符规则")
                } else {
                    matchers += globRule
                    if (normGlob.contains('/') || normGlob.contains("**") || normGlob.any { ch -> ch.code > 0x7F }) {
                        nativeCompatible = false
                    } else {
                        segmentGlobs += normGlob
                    }
                }
            }
        }

        return CompiledRules(
            rules = matchers,
            errors = errors,
            isNativeFastPathCompatible = nativeCompatible,
            nativeSegmentGlobs = if (nativeCompatible) segmentGlobs else emptyList(),
        )
    }

    private fun validateRegex(expr: String): String? {
        if (expr.isEmpty()) return "正则表达式不能为空"
        if (expr.length > MAX_REGEX_LENGTH) return "正则表达式过长（最多 $MAX_REGEX_LENGTH 字符）"
        if (looksLikeCatastrophicReDoS(expr)) return "正则表达式存在嵌套量词或回溯爆炸风险，已拒绝"
        return try {
            Pattern.compile(expr)
            null
        } catch (e: PatternSyntaxException) {
            "正则语法错误：${e.description ?: "格式不合法"}"
        }
    }

    private fun looksLikeCatastrophicReDoS(expr: String): Boolean {
        if (NESTED_QUANTIFIER_REGEX.containsMatchIn(expr)) return true
        if (ALT_QUANTIFIED_GROUP_REGEX.containsMatchIn(expr)) return true
        // 括号栈状态机：捕获多层嵌套量词/分支如 ((a)+)+、(?:(a+))+、(a|(b+))*
        val groupHasRisk = ArrayList<Boolean>()
        var inCharClass = false
        var escaped = false
        var i = 0
        while (i < expr.length) {
            val c = expr[i]
            if (escaped) {
                escaped = false
                i++
                continue
            }
            if (c == '\\') {
                escaped = true
                i++
                continue
            }
            if (inCharClass) {
                if (c == ']') inCharClass = false
                i++
                continue
            }
            when (c) {
                '[' -> inCharClass = true
                '(' -> groupHasRisk.add(false)
                ')' -> {
                    val innerRisk = if (groupHasRisk.isNotEmpty()) {
                        groupHasRisk.removeAt(groupHasRisk.lastIndex)
                    } else {
                        false
                    }
                    val next = expr.getOrNull(i + 1)
                    if (innerRisk && (next == '+' || next == '*' || next == '{')) {
                        return true
                    }
                    if (innerRisk && groupHasRisk.isNotEmpty()) {
                        groupHasRisk[groupHasRisk.lastIndex] = true
                    }
                }
                '+', '*', '{', '|' -> {
                    if (groupHasRisk.isNotEmpty()) {
                        groupHasRisk[groupHasRisk.lastIndex] = true
                    }
                }
            }
            i++
        }
        return false
    }

    private fun compileGlob(glob: String): MatcherRule? {
        if (glob.isBlank()) return null
        val hasSlash = glob.contains('/')
        val regexStr = buildString(glob.length * 2 + 4) {
            append('^')
            var i = 0
            while (i < glob.length) {
                val c = glob[i]
                when (c) {
                    '*' -> {
                        if (i + 1 < glob.length && glob[i + 1] == '*') {
                            if (i + 2 < glob.length && glob[i + 2] == '/') {
                                append("(?:.+/)?")
                                i += 3
                            } else {
                                append(".*")
                                i += 2
                            }
                        } else {
                            append("[^/]*")
                            i++
                        }
                    }
                    '?' -> {
                        append("[^/]")
                        i++
                    }
                    '\\', '.', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|' -> {
                        append('\\').append(c)
                        i++
                    }
                    else -> {
                        append(c)
                        i++
                    }
                }
            }
            append('$')
        }
        return runCatching {
            val pat = Pattern.compile(regexStr, Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE)
            RegexMatcherRule(pattern = pat, matchFullPath = hasSlash)
        }.getOrNull()
    }

    private val NESTED_QUANTIFIER_REGEX = Regex(
        """\((?:[^()\\]|\\.)*[+*](?:[^()\\]|\\.)*\)[+*{?]""",
    )
    private val ALT_QUANTIFIED_GROUP_REGEX = Regex(
        """\((?:[^()\\]|\\.)*\|(?:[^()\\]|\\.)*\)[+*{]""",
    )
}
