package app.gamanga.desktop.core

import app.gamanga.desktop.data.LibraryRepository
import java.io.File
import java.util.UUID

/**
 * 统一插件目录解析与纯 ASCII 路径守护。
 *
 * CONSTRAINT: Windows 上 JCEF（Chromium）、ncnn-vulkan 超分、本地 OCR（Python/OpenCV）等原生组件
 * 均对含中文/非 ASCII 路径存在加载失败或原生崩溃风险；统一归口至单个纯英文目录（plugins/）下按模块分目录存放，
 * 便于用户集中整理，同时兼容老版本已安装的 `cef-root` 不强迫重新下载。
 */
object PluginPaths {

    const val PREF_PLUGIN_ROOT = "plugins.rootDir"

    @Volatile
    private var customRootOverride: String? = null

    fun loadFrom(repository: LibraryRepository) {
        val raw = repository.getPref(PREF_PLUGIN_ROOT)?.trim().orEmpty()
        customRootOverride = raw.takeIf { it.isNotEmpty() && isPureAsciiPath(it) }
    }

    /** 保存用户自定义插件根目录；拒绝含非 ASCII 字符或盘符根目录，成功返回 null，失败返回提示文案。 */
    fun updateCustomRoot(path: String?, repository: LibraryRepository): String? {
        val trimmed = path?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            customRootOverride = null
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
        val file = runCatching { File(trimmed).absoluteFile }.getOrNull()
            ?: return "路径格式无效"
        if (file.parentFile == null) {
            return "不能直接选择磁盘根目录，请指定子文件夹（例如 D:\\GamangaPlugins）"
        }
        return null
    }

    private fun defaultAsciiCandidates(): List<File> = listOfNotNull(
        System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }?.let { File(it, "Gamanga/plugins") },
        System.getenv("ProgramData")?.takeIf { it.isNotBlank() }?.let { File(it, "Gamanga/plugins") },
    )

    /** 当前生效的统一插件根目录（纯 ASCII）。 */
    fun rootDir(): File = resolvePluginRootDir(
        customRoot = customRootOverride,
        envCandidates = defaultAsciiCandidates(),
    )

    internal fun resolvePluginRootDir(
        customRoot: String?,
        envCandidates: List<File>,
        canWrite: (File) -> Boolean = ::isWritableDirCandidate,
    ): File {
        customRoot?.trim()?.takeIf { it.isNotEmpty() && isPureAsciiPath(it) }?.let { raw ->
            val f = File(raw).absoluteFile
            if (f.parentFile != null && canWrite(f)) return f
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

    /** 确保标准英文子目录结构存在，便于用户打开目录时一目了然。 */
    fun ensureSubdirs(): File {
        val root = rootDir()
        runCatching {
            root.mkdirs()
            browserDir().mkdirs()
            translateDir().mkdirs()
            upscaleDir().mkdirs()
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
