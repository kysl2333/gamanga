package app.gamanga.desktop.core

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SafeFileOpsTest {

    private fun withTempDir(block: (Path) -> Unit) {
        val dir = Files.createTempDirectory("gamanga-safe-ops-")
        try {
            block(dir)
        } finally {
            SafeFileOps.deleteTreeSafelyNoFollow(dir)
        }
    }

    @Test
    fun `whitelist delete preserves pre-existing empty foreign subdir while pruning emptied owned subdir`() = withTempDir { root ->
        val target = Files.createDirectories(root.resolve("bundle"))
        val preExistingEmpty = Files.createDirectories(target.resolve("user-empty-dir"))
        val ownedSub = Files.createDirectories(target.resolve("owned-sub"))
        val ownedFile = ownedSub.resolve("lib.bin").also { Files.writeString(it, "payload") }
        val foreignFile = target.resolve("keep.txt").also { Files.writeString(it, "keep") }

        val ok = SafeFileOps.deleteTreeSafelyNoFollow(
            target = target,
            boundaryRoot = root,
            allowedRelativePaths = setOf("owned-sub/lib.bin"),
        )
        assertTrue(ok)
        assertFalse(Files.exists(ownedFile))
        assertFalse(Files.exists(ownedSub), "因删除白名单文件而变空的子目录应回收")
        assertTrue(Files.isDirectory(preExistingEmpty), "原本就存在的外来空子目录不得被删除")
        assertTrue(Files.isRegularFile(foreignFile))
    }

    @Test
    fun `normalizeRelativeKey handles separators and Windows case insensitivity`() {
        val a = SafeFileOps.normalizeRelativeKey("Sub\\File.DLL")
        val b = SafeFileOps.normalizeRelativeKey("/sub/file.dll")
        if (System.getProperty("os.name").lowercase().contains("win")) {
            assertEquals(a, b)
        } else {
            assertEquals("Sub/File.DLL", a)
            assertEquals("sub/file.dll", b)
        }
    }

    @Test
    fun `Windows ancestor junction does not cause false positives on normal child paths`() = withTempDir { root ->
        if (!System.getProperty("os.name").lowercase().contains("win")) return@withTempDir

        val realBase = Files.createDirectories(root.resolve("real-base"))
        val managedRoot = Files.createDirectories(realBase.resolve("managed"))
        val childDir = Files.createDirectories(managedRoot.resolve("manga_1"))
        val childFile = childDir.resolve("001.jpg").also { Files.writeString(it, "img") }
        val ancestorJunction = root.resolve("junction-base")

        val proc = ProcessBuilder(
            "cmd", "/c", "mklink", "/J", ancestorJunction.toAbsolutePath().toString(), realBase.toAbsolutePath().toString(),
        ).redirectErrorStream(true).start()
        assertEquals(0, proc.waitFor(), "创建祖先目录联结失败")

        try {
            val viaJunctionManaged = ancestorJunction.resolve("managed")
            val viaJunctionChildDir = viaJunctionManaged.resolve("manga_1")
            val viaJunctionFile = viaJunctionChildDir.resolve("001.jpg")

            assertTrue(SafeFileOps.isLinkOrJunction(ancestorJunction), "联结本身必须识别为 true")
            assertFalse(SafeFileOps.isLinkOrJunction(viaJunctionManaged), "联结祖先下的普通目录不得误判")
            assertFalse(SafeFileOps.isLinkOrJunction(viaJunctionFile), "联结祖先下的普通文件不得误判")
            assertTrue(
                SafeFileOps.isStrictlyWithinBoundary(viaJunctionChildDir, viaJunctionManaged),
                "联结祖先下的合法子目录必须通过边界校验",
            )
            assertEquals(3L, SafeFileOps.directoryBytesNoFollow(viaJunctionManaged))
            assertTrue(SafeFileOps.deleteTreeSafelyNoFollow(viaJunctionChildDir, boundaryRoot = viaJunctionManaged))
            assertFalse(Files.exists(childFile))
        } finally {
            Files.deleteIfExists(ancestorJunction)
        }
    }

    @Test
    fun `copyTreeSafelyNoFollow refuses nested Windows junction`() = withTempDir { root ->
        if (!System.getProperty("os.name").lowercase().contains("win")) return@withTempDir

        val src = Files.createDirectories(root.resolve("src"))
        Files.writeString(src.resolve("a.txt"), "ok")
        val ext = Files.createDirectories(root.resolve("ext"))
        Files.writeString(ext.resolve("secret.txt"), "do-not-copy")
        val nestedJunction = src.resolve("linked")
        val dst = root.resolve("dst")

        val proc = ProcessBuilder(
            "cmd", "/c", "mklink", "/J", nestedJunction.toAbsolutePath().toString(), ext.toAbsolutePath().toString(),
        ).redirectErrorStream(true).start()
        assertEquals(0, proc.waitFor())

        try {
            assertFalse(SafeFileOps.copyTreeSafelyNoFollow(src, dst))
            assertFalse(Files.exists(dst.resolve("linked/secret.txt")))
        } finally {
            Files.deleteIfExists(nestedJunction)
        }
    }
}
