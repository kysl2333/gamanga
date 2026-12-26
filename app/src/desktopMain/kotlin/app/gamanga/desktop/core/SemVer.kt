package app.gamanga.desktop.core

/**
 * 严格遵循 SemVer 2.0.0 §11 的语义化版本比较器。
 *
 * - 自动忽略前导 `v`/`V` 与 `+build` 构建元数据；
 * - 主版本数字段按数值比较（缺失段补 0）；
 * - 正式版高于同主版本号下的预发布版；
 * - 预发布标识符逐段比较：纯数字段按数值大小比较（如 `alpha.10 > alpha.2`），
 *   数字段优先级低于非数字段，非数字段按 ASCII 字典序比较。
 */
internal object SemVer {

    private data class Parsed(
        val nums: List<Long>,
        val preRelease: List<String>,
    )

    private fun parse(raw: String): Parsed {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V").trim()
        val noBuild = cleaned.substringBefore('+')
        val core = noBuild.substringBefore('-')
        val preRaw = if ('-' in noBuild) noBuild.substringAfter('-').trim() else ""
        val nums = core.split('.')
            .map { seg -> seg.filter { it.isDigit() }.toLongOrNull() ?: 0L }
            .ifEmpty { listOf(0L) }
        val pre = if (preRaw.isEmpty()) {
            emptyList()
        } else {
            preRaw.split('.').map { it.trim() }.filter { it.isNotEmpty() }
        }
        return Parsed(nums, pre)
    }

    /**
     * 比较 [current] 与 [target]：
     * `target > current` 返回正数，相等返回 `0`，`target < current` 返回负数。
     */
    fun compare(current: String, target: String): Int {
        val a = parse(current)
        val b = parse(target)
        val maxLen = maxOf(a.nums.size, b.nums.size)
        for (i in 0 until maxLen) {
            val av = a.nums.getOrElse(i) { 0L }
            val bv = b.nums.getOrElse(i) { 0L }
            if (av != bv) return bv.compareTo(av)
        }
        if (a.preRelease.isEmpty() && b.preRelease.isEmpty()) return 0
        if (a.preRelease.isNotEmpty() && b.preRelease.isEmpty()) return 1
        if (a.preRelease.isEmpty() && b.preRelease.isNotEmpty()) return -1

        val preMax = maxOf(a.preRelease.size, b.preRelease.size)
        for (i in 0 until preMax) {
            val ai = a.preRelease.getOrNull(i)
            val bi = b.preRelease.getOrNull(i)
            if (ai == null && bi != null) return 1
            if (ai != null && bi == null) return -1
            if (ai == null || bi == null) break
            if (ai == bi) continue
            val aNum = ai.toLongOrNull()
            val bNum = bi.toLongOrNull()
            return when {
                aNum != null && bNum != null -> bNum.compareTo(aNum)
                aNum != null -> 1
                bNum != null -> -1
                else -> bi.compareTo(ai)
            }
        }
        return 0
    }

    fun isPreRelease(raw: String): Boolean = parse(raw).preRelease.isNotEmpty()
}
