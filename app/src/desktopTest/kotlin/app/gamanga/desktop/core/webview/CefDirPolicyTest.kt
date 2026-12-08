package app.gamanga.desktop.core.webview

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * CEF 目录策略、安全搬迁与移除结果校验测试。
 */
class CefDirPolicyTest {

    private fun createFakeBundle(dir: File): File {
        dir.mkdirs()
        File(dir, "libcef.dll").writeBytes(ByteArray(1024) { 1 })
        File(dir, "icudtl.dat").writeBytes(ByteArray(512) { 2 })
        return dir
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("gamanga-cef-test-").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `program path with Chinese chars is rejected`() {
        assertTrue(CefRuntime.containsNonAscii("D:/我的漫画库/Gamanga/app/jcef-bundle"))
        assertTrue(CefRuntime.containsNonAscii("C:/Users/张三/AppData/Local/Gamanga/cef-root"))
        assertTrue(CefRuntime.containsNonAscii("D:/我的软件/Gamanga"))
    }

    @Test
    fun `pure ASCII paths are accepted`() {
        assertFalse(CefRuntime.containsNonAscii("C:/Users/alice/AppData/Local/Gamanga/cef-root"))
        assertFalse(CefRuntime.containsNonAscii("C:/Program Files/Gamanga/jcef-bundle"))
        assertFalse(CefRuntime.containsNonAscii("D:/Apps/Gamanga"))
    }

    @Test
    fun `empty path has no non-ASCII char`() {
        assertFalse(CefRuntime.containsNonAscii(""))
    }

    @Test
    fun `resolveCefRootDir skips unwritable ASCII candidate and picks writable one`() = withTempDir { root ->
        val appHome = File(root, "中文目录/app").apply { mkdirs() }
        val unwritable = File(root, "ro/cef-root")
        val writable = File(root, "rw/cef-root")
        val chosen = CefRuntime.resolveCefRootDir(
            explicitDir = null,
            appHome = appHome,
            envCandidates = listOf(unwritable, writable),
            canWrite = { it == writable },
        )
        assertEquals(writable.absolutePath, chosen.absolutePath)
    }

    @Test
    fun `resolveCefRootDir prefers existing valid runtime over empty writable candidate`() = withTempDir { root ->
        val appHome = File(root, "中文目录/app").apply { mkdirs() }
        val emptyFirst = File(root, "first/cef-root")
        val existingSecond = createFakeBundle(File(root, "second/cef-root"))
        val chosen = CefRuntime.resolveCefRootDir(
            explicitDir = null,
            appHome = appHome,
            envCandidates = listOf(emptyFirst, existingSecond),
            canWrite = { true },
        )
        assertEquals(existingSecond.absolutePath, chosen.absolutePath)
    }

    @Test
    fun `migrateBundledRuntime copy fallback stages verifies swaps and cleans source`() = withTempDir { root ->
        val bundled = createFakeBundle(File(root, "中文应用目录/jcef-bundle"))
        val target = File(root, "ascii-target/cef-root")

        val migrated = CefRuntime.migrateBundledRuntime(bundled, target, forceCopyFallback = true)
        assertTrue(migrated)
        assertTrue(CefRuntime.hasNativeLib(target))
        assertEquals(1536L, CefRuntime.directoryBytes(target))
        assertFalse(bundled.exists(), "目标校验就位后应清理原内核目录")
        assertFalse(File(target.parentFile, "${target.name}.migrating").exists(), "不应残留暂存目录")
    }

    @Test
    fun `migrateBundledRuntime skips non-empty unknown target directory`() = withTempDir { root ->
        val bundled = createFakeBundle(File(root, "中文目录/jcef-bundle"))
        val target = File(root, "ascii-target/cef-root").apply { mkdirs() }
        val userFile = File(target, "keep.txt").apply { writeText("do-not-delete") }

        val migrated = CefRuntime.migrateBundledRuntime(bundled, target, forceCopyFallback = true)
        assertFalse(migrated)
        assertTrue(userFile.isFile, "不得覆盖或删除未知非空目标")
        assertTrue(CefRuntime.hasNativeLib(bundled), "源内核应保持完整")
    }

    @Test
    fun `Windows directory junction is detected and protected from migration and removal`() = withTempDir { root ->
        if (!System.getProperty("os.name").lowercase().contains("win")) return@withTempDir

        val realRuntime = createFakeBundle(File(root, "real-runtime"))
        val junctionParent = File(root, "中文应用目录").apply { mkdirs() }
        val junction = File(junctionParent, "jcef-bundle")

        val proc = ProcessBuilder(
            "cmd", "/c", "mklink", "/J", junction.absolutePath, realRuntime.absolutePath,
        ).redirectErrorStream(true).start()
        val rc = proc.waitFor()
        assertEquals(0, rc, "创建测试用目录联结失败")

        try {
            assertTrue(CefRuntime.isLinkOrJunction(junction), "应识别 Windows 目录联结")

            val target = File(root, "ascii-target/cef-root")
            assertFalse(CefRuntime.migrateBundledRuntime(junction, target), "目录联结不得被搬迁")
            assertFalse(target.exists())

            assertFalse(
                CefRuntime.isOwnedRuntimeDir(junction, listOf(junction)),
                "目录联结不得进入递归删除归属范围",
            )
            val cache = File(root, "cef-cache").apply { mkdirs(); File(this, "c.bin").writeBytes(ByteArray(256)) }
            val res = CefRuntime.removeRuntimeDirs(junction, cache, runtimeOwned = false)
            assertTrue(res.runtimeSkipped)
            assertEquals(256L, res.freedBytes)
            assertTrue(CefRuntime.hasNativeLib(realRuntime), "联结指向的真实目录必须完好")
        } finally {
            // 仅删联结入口，不递归删除指向目标
            Files.deleteIfExists(junction.toPath())
        }
    }

    @Test
    fun `removeRuntimeDirs skips unmanaged explicit dir without native lib`() = withTempDir { root ->
        val userDir = File(root, "my-docs").apply { mkdirs() }
        val doc = File(userDir, "notes.txt").apply { writeText("important") }
        val cache = File(root, "cef-cache").apply { mkdirs(); File(this, "a.tmp").writeBytes(ByteArray(300)) }

        val owned = CefRuntime.isOwnedRuntimeDir(userDir, managedDefaultRoots = listOf(File(root, "default/cef-root")))
        assertFalse(owned, "不含 CEF 原生库的自定义路径不得视为受控目录")

        val res = CefRuntime.removeRuntimeDirs(userDir, cache, runtimeOwned = owned)
        assertTrue(res.runtimeSkipped)
        assertFalse(res.fullyRemoved)
        assertEquals(300L, res.freedBytes)
        assertTrue(doc.isFile)
    }

    @Test
    fun `removeRuntimeDirs reports real freed and remaining bytes when file is locked`() = withTempDir { root ->
        val runtime = createFakeBundle(File(root, "cef-root"))
        val cache = File(root, "cef-cache").apply { mkdirs(); File(this, "cache.dat").writeBytes(ByteArray(400)) }
        val lockedDll = File(runtime, "libcef.dll")

        // 在 Windows 上占用并加文件锁，模拟 CEF 运行中无法删除 DLL 的真实场景
        RandomAccessFile(lockedDll, "rw").use { raf ->
            raf.channel.lock().use {
                val res = CefRuntime.removeRuntimeDirs(runtime, cache, runtimeOwned = true)
                if (lockedDll.exists()) {
                    assertFalse(res.fullyRemoved)
                    assertTrue(res.remainingBytes >= 1024L, "被锁文件必须计入 remainingBytes")
                    assertEquals(1536L + 400L - res.remainingBytes, res.freedBytes)
                }
            }
        }

        // 解锁后再次移除应彻底释放
        val retry = CefRuntime.removeRuntimeDirs(runtime, cache, runtimeOwned = true)
        assertTrue(retry.fullyRemoved)
        assertEquals(0L, retry.remainingBytes)
        assertFalse(runtime.exists())
        assertFalse(cache.exists())
    }
}
