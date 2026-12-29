package app.gamanga.desktop.core

import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/**
 * 面向破坏性清理与目录统计的安全文件操作集合。
 *
 * CONSTRAINT: 严禁使用 `File.deleteRecursively()` 或 `File.walkTopDown()` 处理可能包含
 * 符号链接、Windows NTFS 目录联结（Junction）或非应用归属文件的目录；所有递归遍历与删除
 * 均必须以 `NOFOLLOW_LINKS` 校验边界，绝不向下钻取重解析点。
 */
internal object SafeFileOps {

    /**
     * 判断路径自身是否为符号链接或 Windows NTFS 目录联结（Junction）。
     *
     * CONSTRAINT: Windows 上 `mklink /J` 创建的目录联结在 JDK 中 `Files.isSymbolicLink` 可能返回 false，
     * 必须联合检查 `BasicFileAttributes.isOther` 与 `parent.toRealPath().resolve(fileName)` / `path.toRealPath()` 差异，
     * 仅判定目标自身而不受祖先目录联结干扰。
     */
    fun isLinkOrJunction(path: Path): Boolean {
        if (runCatching { Files.isSymbolicLink(path) }.getOrDefault(false)) return true
        val attrs = runCatching {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull()
        if (attrs != null && (attrs.isSymbolicLink || attrs.isOther)) return true
        val abs = path.toAbsolutePath().normalize()
        val parent = abs.parent
        val name = abs.fileName
        if (parent != null && name != null && Files.exists(abs, LinkOption.NOFOLLOW_LINKS)) {
            val expectedReal = runCatching { parent.toRealPath().resolve(name) }.getOrNull()
            val actualReal = runCatching { abs.toRealPath() }.getOrNull()
            if (expectedReal != null && actualReal != null) {
                val same = if (isWindows()) {
                    expectedReal.toString().equals(actualReal.toString(), ignoreCase = true)
                } else {
                    expectedReal == actualReal
                }
                if (!same) return true
            }
        }
        return false
    }

    /**
     * 校验 [target] 严格位于 [boundaryRoot] 之内（不含等于根自身），且规范化路径未通过链接逃逸。
     */
    fun isStrictlyWithinBoundary(target: Path, boundaryRoot: Path): Boolean {
        val normRoot = boundaryRoot.toAbsolutePath().normalize()
        val normTarget = target.toAbsolutePath().normalize()
        if (normTarget == normRoot || !normTarget.startsWith(normRoot)) return false
        if (isLinkOrJunction(normRoot)) return false
        if (Files.exists(normRoot, LinkOption.NOFOLLOW_LINKS)) {
            val realRoot = runCatching { normRoot.toRealPath() }.getOrNull() ?: return false
            val targetParent = normTarget.parent ?: return false
            if (Files.exists(targetParent, LinkOption.NOFOLLOW_LINKS)) {
                val realParent = runCatching { targetParent.toRealPath() }.getOrNull() ?: return false
                if (!realParent.startsWith(realRoot)) return false
            }
        }
        return true
    }

    /**
     * 归一化相对路径为 `/` 分隔键；Windows 下统一转小写以便大小写不敏感匹配。
     */
    fun normalizeRelativeKey(relativePath: Path): String {
        val joined = relativePath.normalize().toString().replace('\\', '/').trimStart('/')
        return if (isWindows()) joined.lowercase() else joined
    }

    fun normalizeRelativeKey(raw: String): String {
        val joined = raw.trim().replace('\\', '/').trimStart('/')
        return if (isWindows()) joined.lowercase() else joined
    }

    /**
     * 安全删除目标文件或目录树：绝不跟随符号链接/目录联结，并强制校验 [boundaryRoot] 边界。
     *
     * 当 [allowedRelativePaths] 非空时，仅删除相对 [target] 位于白名单集合内的常规文件，
     * 随后仅移除因此变空的子目录，完整保留同目录下的非清单文件。
     *
     * @return true 表示本轮所有受控目标均已成功删除（无残留锁定文件或被跳过的重解析点）。
     */
    fun deleteTreeSafelyNoFollow(
        target: Path,
        boundaryRoot: Path? = null,
        allowedRelativePaths: Set<String>? = null,
    ): Boolean {
        val absTarget = target.toAbsolutePath().normalize()
        if (absTarget.parent == null || absTarget.nameCount == 0) return false
        if (boundaryRoot != null && !isStrictlyWithinBoundary(absTarget, boundaryRoot)) return false
        if (!Files.exists(absTarget, LinkOption.NOFOLLOW_LINKS)) return true
        if (isLinkOrJunction(absTarget)) return false

        val normalizedAllowed = allowedRelativePaths?.mapTo(HashSet(allowedRelativePaths.size)) {
            normalizeRelativeKey(it)
        }
        return deleteNodeNoFollow(absTarget, absTarget, normalizedAllowed).ok
    }

    private data class DeleteOutcome(val ok: Boolean, val deletedAny: Boolean)

    private fun deleteNodeNoFollow(
        node: Path,
        treeRoot: Path,
        allowedKeys: Set<String>?,
    ): DeleteOutcome {
        if (!Files.exists(node, LinkOption.NOFOLLOW_LINKS)) return DeleteOutcome(ok = true, deletedAny = false)
        if (isLinkOrJunction(node)) return DeleteOutcome(ok = false, deletedAny = false)

        val attrs = runCatching {
            Files.readAttributes(node, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return DeleteOutcome(ok = false, deletedAny = false)

        if (!attrs.isDirectory) {
            if (allowedKeys != null) {
                val relKey = normalizeRelativeKey(treeRoot.relativize(node))
                if (relKey !in allowedKeys) return DeleteOutcome(ok = true, deletedAny = false)
            }
            val deleted = runCatching { Files.deleteIfExists(node); true }.getOrDefault(false)
            return DeleteOutcome(ok = deleted, deletedAny = deleted)
        }

        var allChildrenOk = true
        var anyChildDeleted = false
        val streamOpened = runCatching {
            Files.newDirectoryStream(node).use { stream ->
                for (child in stream) {
                    val outcome = deleteNodeNoFollow(child, treeRoot, allowedKeys)
                    if (!outcome.ok) allChildrenOk = false
                    if (outcome.deletedAny) anyChildDeleted = true
                }
            }
            true
        }.getOrDefault(false)
        if (!streamOpened) return DeleteOutcome(ok = false, deletedAny = anyChildDeleted)

        if (allowedKeys != null) {
            // 白名单模式下仅回收本轮实际删除过清单文件后变空的目录，不碰原本就为空的外来子目录
            if (anyChildDeleted && isDirectoryEmpty(node)) {
                val removedDir = runCatching { Files.deleteIfExists(node); true }.getOrDefault(false)
                return DeleteOutcome(ok = allChildrenOk && removedDir, deletedAny = true)
            }
            return DeleteOutcome(ok = allChildrenOk, deletedAny = anyChildDeleted)
        }

        if (!allChildrenOk) return DeleteOutcome(ok = false, deletedAny = anyChildDeleted)
        val removedDir = runCatching { Files.deleteIfExists(node); true }.getOrDefault(false)
        return DeleteOutcome(ok = removedDir, deletedAny = removedDir || anyChildDeleted)
    }

    /**
     * 安全复制目录树：仅复制常规目录与常规文件，绝不跟随源目录内的符号链接或目录联结。
     */
    fun copyTreeSafelyNoFollow(source: Path, destination: Path): Boolean {
        val absSrc = source.toAbsolutePath().normalize()
        val absDst = destination.toAbsolutePath().normalize()
        if (!Files.isDirectory(absSrc, LinkOption.NOFOLLOW_LINKS) || isLinkOrJunction(absSrc)) return false
        return copyNodeNoFollow(absSrc, absDst)
    }

    private fun copyNodeNoFollow(src: Path, dst: Path): Boolean {
        if (isLinkOrJunction(src)) return false
        val attrs = runCatching {
            Files.readAttributes(src, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return false
        if (attrs.isDirectory) {
            runCatching { Files.createDirectories(dst) }.onFailure { return false }
            return runCatching {
                Files.newDirectoryStream(src).use { stream ->
                    for (child in stream) {
                        if (!copyNodeNoFollow(child, dst.resolve(child.fileName))) {
                            return@use false
                        }
                    }
                    true
                }
            }.getOrDefault(false)
        }
        if (!attrs.isRegularFile) return false
        return runCatching {
            dst.parent?.let { Files.createDirectories(it) }
            Files.copy(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            true
        }.getOrDefault(false)
    }

    /**
     * 安全统计目录内常规文件总字节数，绝不跟随符号链接或目录联结。
     * 若提供 [allowedRelativePaths]，仅统计相对 [dir] 命中白名单的文件字节数。
     */
    fun directoryBytesNoFollow(dir: Path, allowedRelativePaths: Set<String>? = null): Long {
        val absDir = dir.toAbsolutePath().normalize()
        if (!Files.exists(absDir, LinkOption.NOFOLLOW_LINKS) || isLinkOrJunction(absDir)) return 0L
        val attrs = runCatching {
            Files.readAttributes(absDir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return 0L
        if (!attrs.isDirectory) return 0L

        val normalizedAllowed = allowedRelativePaths?.mapTo(HashSet(allowedRelativePaths.size)) {
            normalizeRelativeKey(it)
        }
        return sumBytesNoFollow(absDir, absDir, normalizedAllowed)
    }

    private fun sumBytesNoFollow(
        node: Path,
        treeRoot: Path,
        allowedKeys: Set<String>?,
    ): Long {
        if (isLinkOrJunction(node)) return 0L
        val attrs = runCatching {
            Files.readAttributes(node, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return 0L
        if (!attrs.isDirectory) {
            if (allowedKeys != null) {
                val relKey = normalizeRelativeKey(treeRoot.relativize(node))
                if (relKey !in allowedKeys) return 0L
            }
            return attrs.size()
        }
        var total = 0L
        runCatching {
            Files.newDirectoryStream(node).use { stream ->
                for (child in stream) {
                    total += sumBytesNoFollow(child, treeRoot, allowedKeys)
                }
            }
        }
        return total
    }

    /**
     * 收集目录内所有常规文件的相对路径（不跟随符号链接或目录联结）。
     */
    fun listRegularRelativePathsNoFollow(dir: Path): List<String> {
        val absDir = dir.toAbsolutePath().normalize()
        if (!Files.exists(absDir, LinkOption.NOFOLLOW_LINKS) || isLinkOrJunction(absDir)) return emptyList()
        val out = mutableListOf<String>()
        collectRelativePathsNoFollow(absDir, absDir, out)
        return out
    }

    private fun collectRelativePathsNoFollow(node: Path, treeRoot: Path, out: MutableList<String>) {
        if (isLinkOrJunction(node)) return
        val attrs = runCatching {
            Files.readAttributes(node, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return
        if (!attrs.isDirectory) {
            out += treeRoot.relativize(node).normalize().toString().replace('\\', '/')
            return
        }
        runCatching {
            Files.newDirectoryStream(node).use { stream ->
                for (child in stream) {
                    collectRelativePathsNoFollow(child, treeRoot, out)
                }
            }
        }
    }

    /**
     * 在 [boundaryRoot] 边界内执行安全原子写入：拒绝符号链接/目录联结，经同目录临时文件写入后原子替换。
     */
    fun writeStringAtomically(target: Path, content: String, boundaryRoot: Path) {
        val normTarget = target.toAbsolutePath().normalize()
        val normRoot = boundaryRoot.toAbsolutePath().normalize()
        require(isStrictlyWithinBoundary(normTarget, normRoot)) {
            "原子写入路径越界：$normTarget"
        }
        val parent = normTarget.parent ?: throw IllegalStateException("缺少父目录：$normTarget")
        Files.createDirectories(parent)
        require(!isLinkOrJunction(parent)) {
            "父目录禁止为符号链接或联结：$parent"
        }
        require(!isLinkOrJunction(normTarget)) {
            "拒绝覆写符号链接或联结：$normTarget"
        }
        val tmp = parent.resolve("${normTarget.fileName}.tmp.${UUID.randomUUID()}")
        try {
            Files.writeString(
                tmp,
                content,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            )
            try {
                Files.move(tmp, normTarget, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, normTarget, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    private fun isDirectoryEmpty(dir: Path): Boolean = runCatching {
        Files.newDirectoryStream(dir).use { !it.iterator().hasNext() }
    }.getOrDefault(false)

    /** 带短暂退避重试删除单个文件，应对 Windows 刚关闭句柄或杀毒软件实时扫描导致的瞬时占用。 */
    suspend fun deleteQuietlyWithRetry(file: java.io.File, attempts: Int = 4, delayMs: Long = 60L): Boolean {
        if (!file.exists()) return true
        repeat(attempts.coerceAtLeast(1)) { idx ->
            if (runCatching { file.delete() }.getOrDefault(false) || !file.exists()) return true
            if (idx < attempts - 1) kotlinx.coroutines.delay(delayMs)
        }
        return !file.exists()
    }

    /** 带短暂退避重试删除目录，复用 [deleteTreeSafelyNoFollow] 拒绝跟随符号链接/联结越界。 */
    suspend fun deleteDirQuietlyWithRetry(dir: java.io.File, attempts: Int = 4, delayMs: Long = 60L): Boolean {
        val path = dir.toPath().toAbsolutePath().normalize()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
        repeat(attempts.coerceAtLeast(1)) { idx ->
            runCatching { deleteTreeSafelyNoFollow(path, boundaryRoot = path.parent) }
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
            if (idx < attempts - 1) kotlinx.coroutines.delay(delayMs)
        }
        return !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("win")
}
