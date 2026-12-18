package app.gamanga.desktop.core

import java.nio.file.Files
import java.nio.file.Path

/**
 * Windows 本机漫画压缩包文件关联（HKCU\Software\Classes，无需管理员权限）。
 *
 * CONSTRAINT: 仅允许关联 .cbz / .cbr / .cb7 漫画归档格式，严禁触碰 .pdf，
 * 避免抢占系统或用户的默认 PDF 阅读器。
 */
internal object WindowsFileAssociation {

    val ALLOWED_EXTENSIONS: Set<String> = setOf(".cbz", ".cbr", ".cb7")
    const val PROG_ID = "Gamanga.ComicArchive"
    private const val PROG_ID_DESC = "Gamanga Comic Archive"

    fun isAllowedExtension(ext: String): Boolean = ext.lowercase() in ALLOWED_EXTENSIONS

    fun buildOpenCommand(executablePath: String): String = "\"$executablePath\" \"%1\""

    fun resolveCurrentExecutablePath(): String? {
        if (!Win32FfmInterop.isWindows()) return null
        val cmd = ProcessHandle.current().info().command().orElse(null)?.trim().orEmpty()
        if (cmd.isEmpty()) return null
        val lower = cmd.lowercase()
        if (!lower.endsWith(".exe")) return null
        if (lower.endsWith("\\java.exe") || lower.endsWith("\\javaw.exe")) return null
        return cmd
    }

    fun isSupported(): Boolean = resolveCurrentExecutablePath() != null

    fun isRegistered(): Boolean {
        if (!Win32FfmInterop.isWindows()) return false
        return ALLOWED_EXTENSIONS.all { ext ->
            Win32FfmInterop.readHkcuString("Software\\Classes\\$ext") == PROG_ID
        }
    }

    fun registerCurrentExecutable(): Result<Unit> {
        val exe = resolveCurrentExecutablePath()
            ?: return Result.failure(IllegalStateException("当前以开发模式运行，仅打包后的桌面程序支持注册文件关联"))
        return register(exe)
    }

    fun register(executablePath: String): Result<Unit> = runCatching {
        check(Win32FfmInterop.isWindows()) { "仅支持 Windows 平台" }
        val progKey = "Software\\Classes\\$PROG_ID"
        val cmd = buildOpenCommand(executablePath)
        check(Win32FfmInterop.writeHkcuString(progKey, null, PROG_ID_DESC) == 0) {
            "写入 ProgID 注册表项失败"
        }
        check(Win32FfmInterop.writeHkcuString("$progKey\\DefaultIcon", null, "\"$executablePath\",0") == 0) {
            "写入文件图标注册表项失败"
        }
        check(Win32FfmInterop.writeHkcuString("$progKey\\shell\\open\\command", null, cmd) == 0) {
            "写入打开命令注册表项失败"
        }
        for (ext in ALLOWED_EXTENSIONS) {
            check(isAllowedExtension(ext))
            check(Win32FfmInterop.writeHkcuString("Software\\Classes\\$ext", null, PROG_ID) == 0) {
                "写入扩展名关联失败：$ext"
            }
        }
        Win32FfmInterop.notifyShellAssocChanged()
    }

    fun unregister(): Result<Unit> = runCatching {
        check(Win32FfmInterop.isWindows()) { "仅支持 Windows 平台" }
        for (ext in ALLOWED_EXTENSIONS) {
            val subKey = "Software\\Classes\\$ext"
            if (Win32FfmInterop.readHkcuString(subKey) == PROG_ID) {
                // CONSTRAINT: 仅删除扩展名键默认值，禁止整树删除，避免误清其他程序注册的 OpenWithProgids / ShellNew。
                val rc = Win32FfmInterop.deleteHkcuValue(subKey, null)
                check(rc == 0 || rc == 2) { "删除扩展名关联失败：$ext ($rc)" }
            }
        }
        val progRc = Win32FfmInterop.deleteHkcuTree("Software\\Classes\\$PROG_ID")
        check(progRc == 0 || progRc == 2) { "删除 ProgID 注册表项失败 ($progRc)" }
        Win32FfmInterop.notifyShellAssocChanged()
    }

    fun extractCliOpenFilePath(args: Array<String>): String? {
        for (raw in args) {
            val candidate = raw.trim().trim('"')
            if (candidate.isEmpty() || candidate.startsWith("-")) continue
            val dotIdx = candidate.lastIndexOf('.')
            if (dotIdx < 0) continue
            val ext = candidate.substring(dotIdx)
            if (isAllowedExtension(ext)) return candidate
        }
        return null
    }

    fun resolveOpenArchivePath(
        rawPath: String?,
        workingDir: Path = Path.of("").toAbsolutePath().normalize(),
    ): Path? {
        val candidate = rawPath?.trim()?.trim('"') ?: return null
        if (candidate.isEmpty() || candidate.contains('\n') || candidate.contains('\r') || candidate.contains('\u0000')) {
            return null
        }
        val parsed = runCatching { Path.of(candidate) }.getOrNull() ?: return null
        val resolved = runCatching {
            (if (parsed.isAbsolute) parsed else workingDir.toAbsolutePath().resolve(parsed))
                .toAbsolutePath()
                .normalize()
        }.getOrNull() ?: return null
        val fileName = resolved.fileName?.toString() ?: return null
        val dotIdx = fileName.lastIndexOf('.')
        if (dotIdx <= 0) return null
        val ext = fileName.substring(dotIdx)
        return resolved.takeIf { isAllowedExtension(ext) }
    }

    fun resolveCliOpenArchivePath(
        args: Array<String>,
        workingDir: Path = Path.of("").toAbsolutePath().normalize(),
    ): Path? {
        val raw = extractCliOpenFilePath(args) ?: return null
        return resolveOpenArchivePath(raw, workingDir)
    }

    fun validateExistingArchivePath(
        rawPath: String?,
        workingDir: Path = Path.of("").toAbsolutePath().normalize(),
    ): Path? {
        val resolved = resolveOpenArchivePath(rawPath, workingDir) ?: return null
        return resolved.takeIf { Files.isRegularFile(it) }
    }
}
