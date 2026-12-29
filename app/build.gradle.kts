import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.io.File
import java.time.Duration
import java.util.Properties

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.sqldelight)
}

// CONSTRAINT: 非 ASCII 工作路径下，Gradle 测试 worker 的 @argfile 在 Windows 中文区域设置下可能解码错乱。
// 支持通过 -Pgamanga.buildDir / -Dgamanga.buildDir / 环境变量 GAMANGA_BUILD_DIR / 根 local.properties 覆写到 ASCII 路径；
// 未配置时使用标准默认构建目录，确保公开源码在任意机器开箱可构建。
fun resolveCustomBuildDir(): String? {
    val prop = providers.gradleProperty("gamanga.buildDir").orNull
        ?: providers.systemProperty("gamanga.buildDir").orNull
        ?: providers.environmentVariable("GAMANGA_BUILD_DIR").orNull
    if (!prop.isNullOrBlank()) return prop.trim()
    val localPropsFile = rootProject.file("local.properties")
    if (localPropsFile.isFile) {
        val props = Properties()
        localPropsFile.inputStream().use { props.load(it) }
        val localVal = props.getProperty("gamanga.buildDir")
        if (!localVal.isNullOrBlank()) return localVal.trim()
    }
    return null
}

resolveCustomBuildDir()?.let { customDir ->
    layout.buildDirectory.set(File(customDir))
}

val appVersion: String = providers.gradleProperty("gamanga.version").get().trim()
// CONSTRAINT: Windows jpackage MSI/EXE 仅接受主版本号 >= 1 的纯数字 Major.Minor.Build 格式；
// 预发布后缀与 0.x 开发版本号保留在 BuildInfo.VERSION 供运行时展示。
val nativePackageVersion: String = run {
    val numeric = appVersion.substringBefore('-').substringBefore('+').trim()
    val major = numeric.substringBefore('.').toIntOrNull()
    if (numeric.isBlank() || major == null || major < 1) "1.0.0" else numeric
}

val generatedBuildInfoDir = layout.buildDirectory.dir("generated/source/buildInfo/desktopMain/kotlin")
val generateBuildInfo by tasks.registering {
    inputs.property("appVersion", appVersion)
    outputs.dir(generatedBuildInfoDir)
    doLast {
        val outFile = generatedBuildInfoDir.get()
            .file("app/gamanga/desktop/core/BuildInfo.kt").asFile
        outFile.parentFile.mkdirs()
        outFile.writeText(
            """
            package app.gamanga.desktop.core

            internal object BuildInfo {
                const val VERSION = "$appVersion"
            }
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
    }
}

kotlin {
    jvmToolchain(25)
    jvm("desktop") {
        if (providers.gradleProperty("gamanga.werror").orNull == "1") {
            compilerOptions {
                allWarningsAsErrors.set(true)
            }
        }
    }
    sourceSets {
        val desktopMain by getting {
            kotlin.srcDir(generateBuildInfo)
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(libs.compose.material3)
                implementation(libs.sqldelight.sqlite.driver)
                implementation(libs.sqldelight.coroutines.extensions)
                implementation(libs.jcefmaven)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.kotlinx.coroutines.core)
                // CONSTRAINT: 必须保留 kotlinx-coroutines-swing。Compose Desktop 默认不注册 Dispatchers.Main，
                // 缺失会导致依赖 Main dispatcher 的协程（如备份导入进度回调）直接抛 IllegalStateException。
                implementation(libs.kotlinx.coroutines.swing)
                implementation(libs.junrar)
                implementation(libs.commons.compress)
                implementation(libs.tukaani.xz)
                implementation(libs.pdfbox)
            }
        }
        val desktopTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.sqldelight.sqlite.driver)
                implementation(libs.sqldelight.coroutines.extensions)
                implementation(libs.kotlinx.coroutines.test)
                implementation(compose.desktop.uiTestJUnit4)
            }
        }
    }
}

sqldelight {
    databases {
        create("GamangaDatabase") {
            packageName.set("app.gamanga.desktop.db")
        }
    }
}

// CONSTRAINT: 测试 JVM 必须与 application.jvmArgs 保持相同的 --add-opens，
// 否则 JCEF OSR 反射 sun.awt 完成 WGL 像素格式匹配会失败；全量单测近千项且含 Compose 渲染，预留 10 分钟超时。
tasks.withType<Test>().configureEach {
    jvmArgs(
        "-XX:+UseCompactObjectHeaders",
        "--enable-native-access=ALL-UNNAMED",
        "--add-opens=java.desktop/sun.awt=ALL-UNNAMED",
        "--add-opens=java.desktop/sun.awt.windows=ALL-UNNAMED",
    )
    timeout.set(Duration.ofMinutes(10))
    System.getProperty("gamanga.adblock")?.let { systemProperty("gamanga.adblock", it) }
    System.getProperty("gamanga.contract")?.let { systemProperty("gamanga.contract", it) }
    System.getProperty("gamanga.network")?.let { systemProperty("gamanga.network", it) }
    System.getProperty("gamanga.perf")?.let { systemProperty("gamanga.perf", it) }

    // CONSTRAINT: 测试进程默认强制隔离 LOCALAPPDATA 到构建目录，避免读写宿主日常数据；
    // 仅在显式提供 gamanga.testLocalAppData / GAMANGA_TEST_LOCALAPPDATA 时使用指定隔离路径。
    val explicitTestLocalAppData = providers.systemProperty("gamanga.testLocalAppData").orNull
        ?: providers.gradleProperty("gamanga.testLocalAppData").orNull
        ?: providers.environmentVariable("GAMANGA_TEST_LOCALAPPDATA").orNull
    val isolatedLocalAppDataDir = if (!explicitTestLocalAppData.isNullOrBlank()) {
        File(explicitTestLocalAppData.trim()).absoluteFile
    } else {
        layout.buildDirectory.dir("test-localappdata").get().asFile.absoluteFile
    }
    environment("LOCALAPPDATA", isolatedLocalAppDataDir.absolutePath)

    val fontProbeOutDir = System.getProperty("gamanga.fontProbeOutDir")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: layout.buildDirectory.dir("test-artifacts/font-probe").get().asFile.absolutePath
    systemProperty("gamanga.fontProbeOutDir", fontProbeOutDir)

    doFirst {
        isolatedLocalAppDataDir.mkdirs()
    }

    // CONSTRAINT: CefApp 为进程级单例，默认排除 WebViewIntegrationTest 以避免与非 WebView 单测混跑或触发图形上下文依赖；
    // 仅在显式传 -Dgamanga.includeWebView=1 或 -Dgamanga.excludeWebView=0（且未同时传 excludeWebView=1）时纳入。
    val includeWebView = System.getProperty("gamanga.includeWebView") == "1" ||
        System.getProperty("gamanga.excludeWebView") == "0"
    val excludeWebView = System.getProperty("gamanga.excludeWebView") == "1" || !includeWebView
    if (excludeWebView) {
        exclude("**/WebViewIntegrationTest*")
    }
}

// CONSTRAINT:
// 1) Skia 像素位于 Native 堆外，Java 堆仅存轻量外壳。显式收紧 -Xms/-Xmx 并启用 G1 并发周期回收
//    与 ExplicitGCInvokesConcurrent，让淘汰节流 System.gc() 走后台并发回收堆外 SkBitmap 原生像素而不阻塞绘制线程；
//    -XX:MaxGCPauseMillis=16 控制单次停顿不掉帧。
// 2) JDK 17+ 模块封装下必须放开 sun.awt / sun.awt.windows，否则 JCEF OSR 无法获取 GraphicsConfiguration。
val appJvmArgs = listOf(
    "-Xms64m",
    "-Xmx1024m",
    "-XX:SoftMaxHeapSize=384m",
    "-XX:+UseG1GC",
    "-XX:+UseCompactObjectHeaders",
    "-XX:MaxGCPauseMillis=16",
    "-XX:+G1PeriodicGCInvokesConcurrent",
    "-XX:+ExplicitGCInvokesConcurrent",
    "-XX:G1PeriodicGCInterval=10000",
    "-XX:G1PeriodicGCSystemLoadThreshold=0",
    "--enable-native-access=ALL-UNNAMED",
    "--add-opens=java.desktop/sun.awt=ALL-UNNAMED",
    "--add-opens=java.desktop/sun.awt.windows=ALL-UNNAMED",
)

compose {
    desktop {
        application {
            mainClass = "app.gamanga.desktop.MainKt"
            // CONSTRAINT: Gradle Daemon 运行在 JDK 21，必须显式将打包与运行时的 javaHome 绑定至 JDK 25 Toolchain，
            // 否则 jlink/jpackage 会误打入 JDK 21 运行时导致 class v69 与 -XX:+UseCompactObjectHeaders 启动失败。
            javaHome = javaToolchains.launcherFor {
                languageVersion.set(JavaLanguageVersion.of(25))
            }.get().metadata.installationPath.asFile.absolutePath
            jvmArgs += appJvmArgs
            nativeDistributions {
                // CONSTRAINT: jpackage 精简 JRE 不会自动包含 java.sql、java.net.http 等模块，
                // 缺失只在打包版启动/联网时抛 NoClassDefFoundError，开发态完整 JDK 下不会暴露。
                // 增减依赖后需重跑 `jdeps --print-module-deps` 并实测打包产物。
                modules(
                    "java.sql",          // SQLDelight / DriverManager
                    "java.net.http",     // HttpClient
                    "java.desktop",      // AWT / Swing / 剪贴板 / FileDialog
                    "java.prefs",        // jdeps 依赖
                    "java.instrument",   // sqlite-jdbc
                    "java.compiler",     // sqlite-jdbc
                    "java.logging",      // JCEF / java.util.logging
                    "java.naming",       // JDBC / URL 处理
                    "java.management",   // MXBean 探测
                    "jdk.management",    // com.sun.management.OperatingSystemMXBean（系统总内存自适应探测）
                    "java.xml",          // 备份与序列化
                    "jdk.crypto.ec",     // HTTPS ECDHE 曲线，缺失会导致多数站点 TLS 握手失败
                    "jdk.charsets",      // GBK/GB18030 等扩展字符集，缺失会导致打包版读取中文 ZIP/SMB 抛异常
                    "jdk.zipfs",         // jar 文件系统
                    "jdk.unsupported",   // Windows ExtendedWatchEventModifier.FILE_TREE 目录树监听
                )
                targetFormats(TargetFormat.Exe, TargetFormat.Msi)
                // CONSTRAINT: Windows 安装包与可分发包名需使用 ASCII；description 写入 EXE FileDescription 供任务管理器显示为 Gamanga。
                packageName = "Gamanga"
                packageVersion = nativePackageVersion
                description = "Gamanga"
                windows {
                    // CONSTRAINT: jpackage 在 Windows 上只接受 .ico 格式图标，传 PNG 会构建失败。
                    iconFile.set(project.file("src/desktopMain/resources/brand/app.ico"))
                    menuGroup = "Gaaa漫画"
                    shortcut = true
                    menu = true
                }
            }
        }
    }
}

/**
 * 将 desktopMain 运行时 classpath 写入固定路径 `app/build/classpath.txt` 与 `app/build/jvm.args`，
 * 供本地快速启动脚本通过 Java `@argfile` 直接启动（绕开 Windows cmd 命令行长度上限与 Gradle 启动耗时）。
 */
tasks.register("writeClasspath") {
    dependsOn("desktopJar")
    doLast {
        // CONSTRAINT: Java @argfile 中反斜杠是转义符，必须统一转换为正斜杠。
        val cp = sourceSets["desktopMain"].runtimeClasspath.files
            .joinToString(";") { it.absolutePath.replace('\\', '/') }
        // CONSTRAINT: 无论 layout.buildDirectory 是否重定向，此处固定写入 app/build/ 供启动脚本读取。
        val out = file("build/classpath.txt")
        out.parentFile.mkdirs()
        out.writeText(cp)
        val args = buildString {
            appJvmArgs.forEach { appendLine(it) }
            appendLine("-cp \"$cp\"")
            appendLine("app.gamanga.desktop.MainKt")
        }
        file("build/jvm.args").writeText(args)
        println("classpath.txt / jvm.args 已写入（classpath ${cp.length} 字符）")
    }
}
