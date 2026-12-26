package app.gamanga.desktop.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 通用隐私门禁（面向公开源码）。
 *
 * CONSTRAINT: 仅包含与机器无关的通用防泄露规则（真实用户目录、个人邮箱、疑似密钥赋值）。
 * 开发者个人或本机专属敏感词由开发仓私有审计脚本管理，绝不以明文或拆分字符串形式写进公开源码。
 */
class PrivacyGuardTest {

    /** 允许出现在 `C:/Users/` 后面的示例占位名。 */
    private val allowedUsers = setOf(
        "张三", "李四", "王五", "alice", "bob", "user", "username",
        "someone", "test", "public", "用户名", "name",
    )

    /** 允许出现在界面占位符与单测夹具中的标准示例内网 IP。 */
    private val allowedPrivateIps = setOf(
        "192.168.1.1", "192.168.1.10", "192.168.0.1",
        "10.0.0.1", "10.0.0.2", "172.16.0.1",
    )

    private val userPath = Regex("""[Cc]:[\\/]Users[\\/]([^\\/\s"'`]+)""")
    private val privateIpv4 = Regex(
        """(?<![0-9.])(""" +
            """10\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)""" +
            """|172\.(?:1[6-9]|2\d|3[01])\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)""" +
            """|192\.168\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)""" +
            """|169\.254\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)""" +
            """)(?![0-9.])""",
    )
    private val email = Regex("""[\w.+-]+@(?:qq|gmail|163|outlook|126)\.com""")
    private val secretAssign = Regex(
        """(?i)(access[_-]?token|api[_-]?key|secret|password|passwd)\s*[=:]\s*["'][^"']{8,}""",
    )

    private val textExtensions = setOf("kt", "kts", "sq", "md", "json", "properties", "xml", "txt", "cfg")

    @Test
    fun `源码与构建脚本不含通用隐私泄露模式`() {
        val appDir = listOf(File("."), File("app"))
            .firstOrNull { File(it, "src").isDirectory }
        assertTrue(appDir != null, "找不到 app 目录（工作目录=${File(".").absolutePath}）")

        val targets = buildList {
            val buildScript = File(appDir, "build.gradle.kts")
            if (buildScript.isFile) add(buildScript)
            File(appDir, "src").walkTopDown()
                .filter { it.isFile && it.extension.lowercase() in textExtensions }
                .filter { it.name != "PrivacyGuardTest.kt" }
                .forEach { add(it) }
        }

        val violations = mutableListOf<String>()
        targets.forEach { file ->
            file.readLines(Charsets.UTF_8).forEachIndexed { index, line ->
                userPath.findAll(line).forEach { match ->
                    val name = match.groupValues[1]
                    if (name !in allowedUsers) {
                        violations += "${file.path}:${index + 1} 含非占位用户路径「$name」"
                    }
                }
                privateIpv4.findAll(line).forEach { match ->
                    val ip = match.groupValues[1]
                    if (ip !in allowedPrivateIps) {
                        violations += "${file.path}:${index + 1} 含疑似真实内网 IP「$ip」"
                    }
                }
                email.find(line)?.let {
                    violations += "${file.path}:${index + 1} 含个人邮箱「${it.value}」"
                }
                secretAssign.find(line)?.let {
                    violations += "${file.path}:${index + 1} 含疑似凭据赋值「${it.value.take(40)}」"
                }
            }
        }

        assertTrue(
            violations.isEmpty(),
            "发现疑似隐私或凭据泄露：\n" + violations.joinToString("\n"),
        )
    }
}
