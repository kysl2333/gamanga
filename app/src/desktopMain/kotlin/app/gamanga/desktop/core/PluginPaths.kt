package app.gamanga.desktop.core

import app.gamanga.desktop.data.LibraryRepository
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 统一插件目录解析与纯 ASCII 路径守护。
 *
 * CONSTRAINT: Windows 上 JCEF（Chromium）、ncnn-vulkan 超分、本地 OCR（Python/OpenCV）等原生组件
 * 均对含中文/非 ASCII 路径存在加载失败或原生崩溃风险；统一归口至单个纯英文目录（plugins/）下按模块分目录存放，
 * 便于用户集中整理，同时兼容老版本已安装的 `cef-root` 不强迫重新下载。
 */
object PluginPaths {

    const val PREF_PLUGIN_ROOT = "plugins.rootDir"

    // CONSTRAINT: SetDllDirectoryW mutates process-global DLL search state on Windows;
    // all native bridges must serialize SetDllDirectoryW -> SymbolLookup.libraryLookup -> restore on this lock.
    internal val nativeDllSearchLock = Any()

    @Volatile
    private var bundledSeedLatch: CountDownLatch? = null
    private val bundledSeedCompleted = AtomicBoolean(true)

    fun isBundledSeedComplete(): Boolean = bundledSeedCompleted.get()

    /** 等待随包原生 DLL 种子同步完成（未触发同步时立即返回）。 */
    fun awaitBundledSeedReady(timeoutMs: Long = 2000L): Boolean {
        val latch = bundledSeedLatch ?: return true
        return runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    private fun fileSha256(file: File): String? = runCatching {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

    @Volatile
    private var customRootOverride: String? = null

    private data class CachedRootDir(val customRoot: String?, val dir: File)

    @Volatile
    private var cachedRoot: CachedRootDir? = null

    internal fun invalidateRootCache() {
        cachedRoot = null
    }

    fun loadFrom(repository: LibraryRepository) {
        val raw = repository.getPref(PREF_PLUGIN_ROOT)?.trim().orEmpty()
        customRootOverride = raw.takeIf { it.isNotEmpty() && isPureAsciiPath(it) }
        cachedRoot = null
    }

    /** 保存用户自定义插件根目录；拒绝含非 ASCII 字符或盘符根目录，成功返回 null，失败返回提示文案。 */
    fun updateCustomRoot(path: String?, repository: LibraryRepository): String? {
        val trimmed = path?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            customRootOverride = null
            cachedRoot = null
            app.gamanga.desktop.core.webview.CefRuntime.invalidateSizeCache()
            repository.setPrefAsync(PREF_PLUGIN_ROOT, "")
            return null
        }
        val err = validatePluginRootPath(trimmed)
        if (err != null) return err
        val dir = File(trimmed).absoluteFile
        if (!isWritableDirCandidate(dir)) {
            return "该目录不可写，请更换有写入权限的纯英文目录"
        }
        runCatching { dir.mkdirs() }
        customRootOverride = dir.absolutePath
        cachedRoot = CachedRootDir(dir.absolutePath, dir)
        app.gamanga.desktop.core.webview.CefRuntime.invalidateSizeCache()
        repository.setPrefAsync(PREF_PLUGIN_ROOT, dir.absolutePath)
        return null
    }

    fun currentCustomRoot(): String? = customRootOverride

    fun isPureAsciiPath(path: String): Boolean =
        path.isNotBlank() && path.none { it.code > 0x7F }

    /** 校验插件根目录是否满足纯 ASCII、非盘符根目录等安全条件。 */
    fun validatePluginRootPath(path: String): String? {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return "路径不能为空"
        if (!isPureAsciiPath(trimmed)) {
            return "插件目录必须使用纯英文/ASCII 路径（含中文路径会导致浏览器内核与超分引擎崩溃）"
        }
        val normalizedPath = runCatching { java.nio.file.Paths.get(trimmed).toAbsolutePath().normalize() }.getOrNull()
            ?: return "路径格式无效"
        if (normalizedPath.parent == null || normalizedPath.nameCount == 0) {
            return "不能直接选择磁盘根目录，请指定子文件夹（例如 D:\\GamangaPlugins）"
        }
        return null
    }

    private fun defaultAsciiCandidates(): List<File> = listOfNotNull(
        System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }?.let { File(it, "Gamanga/plugins") },
        System.getenv("ProgramData")?.takeIf { it.isNotBlank() }?.let { File(it, "Gamanga/plugins") },
    )

    /** 仅返回已缓存的插件根目录（零磁盘 IO），供 UI 首帧占位。 */
    fun cachedRootDirOrNull(): File? =
        cachedRoot?.takeIf { it.customRoot == customRootOverride }?.dir

    /** 当前生效的统一插件根目录（纯 ASCII；缓存已验证的可写路径，仅配置变更时失效重建）。 */
    fun rootDir(): File {
        val override = customRootOverride
        cachedRoot?.takeIf { it.customRoot == override }?.let { return it.dir }
        val resolved = resolvePluginRootDir(
            customRoot = override,
            envCandidates = defaultAsciiCandidates(),
        )
        cachedRoot = CachedRootDir(override, resolved)
        return resolved
    }

    internal fun resolvePluginRootDir(
        customRoot: String?,
        envCandidates: List<File>,
        canWrite: (File) -> Boolean = ::isWritableDirCandidate,
    ): File {
        customRoot?.trim()?.takeIf { it.isNotEmpty() && isPureAsciiPath(it) }?.let { raw ->
            val norm = runCatching { java.nio.file.Paths.get(raw).toAbsolutePath().normalize() }.getOrNull()
            val f = norm?.toFile()
            if (norm != null && norm.parent != null && norm.nameCount > 0 && f != null && canWrite(f)) return f
        }
        val asciiCandidates = envCandidates.filter { isPureAsciiPath(it.absolutePath) }
        asciiCandidates.firstOrNull { it.isDirectory && canWrite(it) }?.let { return it }
        asciiCandidates.firstOrNull { canWrite(it) }?.let { return it }
        return asciiCandidates.firstOrNull()
            ?: File(System.getProperty("java.io.tmpdir"), "Gamanga/plugins")
    }

    /** 内嵌浏览器内核目录（plugins/browser）。 */
    fun browserDir(): File = File(rootDir(), "browser")

    /** AI 翻译扩展目录（plugins/translate，预留本地 OCR/缓存）。 */
    fun translateDir(): File = File(rootDir(), "translate")

    /** 漫画超分辨率引擎目录（plugins/upscale，预留 Waifu2x / Real-ESRGAN / Anime4K）。 */
    fun upscaleDir(): File = File(rootDir(), "upscale")

    /** 第三方漫画源 JS 插件目录（plugins/sources，与原生 AI/归档组件隔离）。 */
    fun sourcePluginsDir(): File = File(rootDir(), "sources")

    /**
     * 若随完整版发行包附带了 `<appDir>/plugins`，在后台将缺失的底座与轻量模型按原子方式补齐到纯 ASCII 插件目录。
     * 不覆盖用户已更新或自行下载的现有文件；即使完整版解压在中文路径下也能正常开箱使用本地 AI 能力。
     */
    fun seedBundledPluginsAsync() {
        val bundled = resolveBundledPluginsDir() ?: return
        val targetRoot = rootDir()
        val latch = CountDownLatch(1)
        bundledSeedLatch = latch
        bundledSeedCompleted.set(false)
        kotlin.concurrent.thread(start = true, isDaemon = true, name = "gamanga-plugin-seed") {
            try {
                runCatching { seedBundledPlugins(bundled, targetRoot) }
                    .onFailure { AppLog.w("PluginPaths", "同步随包插件失败：${it.message}") }
            } finally {
                bundledSeedCompleted.set(true)
                latch.countDown()
            }
        }
    }

    internal fun resolveBundledPluginsDir(appPathProp: String? = System.getProperty("jpackage.app-path")): File? {
        val raw = appPathProp?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val appDir = File(raw).absoluteFile.parentFile ?: return null
        val candidate = File(appDir, "plugins")
        return candidate.takeIf { it.isDirectory }
    }

    internal fun seedBundledPlugins(bundledRoot: File, targetRoot: File): Int {
        if (!bundledRoot.isDirectory) return 0
        val bundledCanon = runCatching { bundledRoot.canonicalFile }.getOrDefault(bundledRoot.absoluteFile)
        val targetCanon = runCatching { targetRoot.canonicalFile }.getOrDefault(targetRoot.absoluteFile)
        if (bundledCanon == targetCanon) return 0
        var copied = 0
        bundledCanon.walkTopDown().forEach { src ->
            if (!src.isFile || src.length() <= 0L) return@forEach
            val rel = src.relativeTo(bundledCanon).path
            val dst = File(targetCanon, rel)
            val isNativeBinary = src.extension.lowercase() in setOf("dll", "exe", "so", "dylib")
            if (dst.isFile && dst.length() > 0L) {
                if (!isNativeBinary) return@forEach
                if (dst.length() == src.length()) {
                    val srcHash = fileSha256(src)
                    val dstHash = fileSha256(dst)
                    if (srcHash != null && srcHash == dstHash) return@forEach
                }
            }
            dst.parentFile?.mkdirs()
            val part = File(dst.parentFile, "${dst.name}.seed.part")
            runCatching {
                src.copyTo(part, overwrite = true)
                try {
                    java.nio.file.Files.move(
                        part.toPath(),
                        dst.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    java.nio.file.Files.move(
                        part.toPath(),
                        dst.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    )
                }
                copied++
            }.onFailure {
                runCatching { part.delete() }
            }
        }
        return copied
    }

    /** 确保标准英文子目录结构存在，便于用户打开目录时一目了然。 */
    fun ensureSubdirs(): File {
        val root = rootDir()
        runCatching {
            root.mkdirs()
            browserDir().mkdirs()
            translateDir().mkdirs()
            upscaleDir().mkdirs()
            sourcePluginsDir().mkdirs()
        }
        return root
    }

    internal fun isWritableDirCandidate(dir: File): Boolean {
        var probeParent: File? = dir.absoluteFile
        while (probeParent != null && !probeParent.exists()) {
            probeParent = probeParent.parentFile
        }
        if (probeParent == null || !probeParent.isDirectory) return false
        val probe = File(probeParent, ".gamanga-plugin-probe-${UUID.randomUUID()}")
        return try {
            if (!probe.createNewFile()) false
            else {
                probe.delete()
                true
            }
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { if (probe.exists()) probe.delete() }
        }
    }
}
