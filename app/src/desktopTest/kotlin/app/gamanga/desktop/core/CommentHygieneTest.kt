package app.gamanga.desktop.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 源码与构建脚本的注释卫生门禁（源头纯净）。
 *
 * 注释只保留关键技术约束与防错原因（平台/依赖约束、时序耦合、外部协议契约、兼容性语义）；
 * 内部台账编号、开发批次/轮次、过程日期、需求原话与内部文档路径不应进入源码。
 */
class CommentHygieneTest {

    private val rules = listOf(
        Regex("""(?<![A-Za-z0-9])[RFTP]-\d+""") to "内部台账编号",
        Regex("""批次\s*\d+""") to "开发批次号",
        Regex("""第[一二三四五六七八九十\d]{1,3}轮""") to "开发轮次编号",
        Regex("""\b20\d{2}-\d{2}-\d{2}\b""") to "开发日期记录",
        Regex("""用户\s*(要求|说|反馈|口径|指出|明确|希望|觉得|认为)""") to "开发过程叙述",
        Regex("""原话""") to "需求原话引用",
        Regex("""docs/(plan|sources|agents|engineering|ui|archive)/""") to "内部文档引用",
    )

    private val trailingComment = Regex("""\s//(.*)$""")

    private fun extractComment(line: String): String? {
        val trimmed = line.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
            return trimmed
        }
        return trailingComment.find(line)?.let { "//" + it.groupValues[1] }
    }

    @Test
    fun `源码与构建脚本注释不含内部开发痕迹`() {
        val appDir = listOf(File("."), File("app"))
            .firstOrNull { File(it, "src").isDirectory }
        assertTrue(appDir != null, "找不到 app 目录（工作目录=${File(".").absolutePath}）")

        val targets = buildList {
            val buildScript = File(appDir, "build.gradle.kts")
            if (buildScript.isFile) add(buildScript)
            File(appDir, "src").walkTopDown()
                .filter { it.isFile && it.extension.lowercase() in setOf("kt", "kts") }
                .filter { it.name != "CommentHygieneTest.kt" }
                .forEach { add(it) }
        }

        val violations = mutableListOf<String>()
        targets.forEach { file ->
            file.readLines(Charsets.UTF_8).forEachIndexed { index, line ->
                val comment = extractComment(line) ?: return@forEachIndexed
                // 仅精确排除 UTF-8 避免误匹配 F-8，不跳过整行其他内容
                val commentForTag = comment.replace("UTF-8", "UTF_8")
                rules.forEach { (regex, why) ->
                    val target = if (why == "内部台账编号") commentForTag else comment
                    if (regex.containsMatchIn(target)) {
                        violations += "${file.path}:${index + 1} 含$why：${comment.take(80)}"
                    }
                }
            }
        }

        assertTrue(
            violations.isEmpty(),
            "注释中包含内部开发痕迹（请保留纯技术约束，过程信息移至提交记录或内部文档）：\n" +
                violations.joinToString("\n"),
        )
    }
}
