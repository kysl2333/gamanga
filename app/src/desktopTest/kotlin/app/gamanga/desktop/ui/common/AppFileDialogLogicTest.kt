package app.gamanga.desktop.ui.common

import app.gamanga.desktop.ui.local.collectImportableTargetsAsync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppFileDialogLogicTest {

    @Test
    fun `splitPathBreadcrumbs produces ordered path chain from root to leaf`() {
        val dir = Files.createTempDirectory("gamanga-crumbs").toFile()
        try {
            val child = File(dir, "sub-folder").apply { mkdirs() }
            val crumbs = splitPathBreadcrumbs(child)
            assertTrue(crumbs.size >= 2)
            assertEquals("sub-folder", crumbs.last().label)
            assertEquals(child.absolutePath, crumbs.last().file.absolutePath)
            assertEquals(dir.absolutePath, crumbs[crumbs.lastIndex - 1].file.absolutePath)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `filterAndSortEntries puts directories first with natural order and extension filter`() {
        val dir = Files.createTempDirectory("gamanga-entries").toFile()
        try {
            val d10 = File(dir, "vol10").apply { mkdirs() }
            val d2 = File(dir, "vol2").apply { mkdirs() }
            val f10 = File(dir, "ch10.cbz").apply { writeBytes(byteArrayOf(1)) }
            val f2 = File(dir, "ch2.cbz").apply { writeBytes(byteArrayOf(1, 2)) }
            val txt = File(dir, "readme.txt").apply { writeText("ignore") }
            val hidden = File(dir, ".hidden.cbz").apply { writeBytes(byteArrayOf(1)) }

            val sorted = filterAndSortEntries(
                entries = listOf(txt, f10, d10, hidden, f2, d2),
                directoriesOnly = false,
                extensions = setOf("cbz"),
                query = "",
                sortOrder = FileSortOrder.NAME_ASC,
            )
            assertEquals(listOf("vol2", "vol10", "ch2.cbz", "ch10.cbz"), sorted.map { it.name })

            val dirOnly = filterAndSortEntries(
                entries = listOf(f2, d10, d2),
                directoriesOnly = true,
                extensions = emptySet(),
                query = "2",
                sortOrder = FileSortOrder.NAME_ASC,
            )
            assertEquals(listOf("vol2"), dirOnly.map { it.name })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `resolveSaveTarget appends extension and rejects invalid characters`() {
        val dir = Files.createTempDirectory("gamanga-save").toFile()
        try {
            assertEquals(File(dir, "my-book.cbz"), resolveSaveTarget(dir, "my-book", "cbz"))
            assertEquals(File(dir, "my-book.cbz"), resolveSaveTarget(dir, "my-book.CBZ", "cbz"))
            assertNull(resolveSaveTarget(dir, "   ", "cbz"))
            assertNull(resolveSaveTarget(dir, "bad:name", "cbz"))
            assertNull(resolveSaveTarget(dir, "..", "cbz"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `resolveDesktopDir returns an existing directory`() {
        val desktop = resolveDesktopDir()
        assertTrue(desktop != null && desktop.isDirectory)
    }

    @Test
    fun `splitPathBreadcrumbs keeps non-blank labels for UNC paths`() {
        val crumbs = splitPathBreadcrumbs(File("""\\192.168.1.10\comics\manga-one"""))
        assertTrue(crumbs.isNotEmpty())
        assertTrue(crumbs.all { it.label.isNotBlank() })
        assertEquals("manga-one", crumbs.last().label)
    }

    @Test
    fun `directory snapshot loader cancels slow navigation and drops stale late results`() = runBlocking {
        val slowDir = File("slow-smb-dir")
        val fastDir = File("fast-local-dir")
        val slowStarted = CompletableDeferred<Unit>()
        val releaseSlow = CompletableDeferred<Unit>()
        val slowCancelled = AtomicBoolean(false)
        val publishedDirs = mutableListOf<String>()

        val loader = DirectorySnapshotLoader(
            loadOnIo = { dir ->
                if (dir == slowDir) {
                    slowStarted.complete(Unit)
                    try {
                        releaseSlow.await()
                    } catch (ce: CancellationException) {
                        slowCancelled.set(true)
                        throw ce
                    }
                    DirectorySnapshotResult.Loaded(dir, emptyList())
                } else {
                    DirectorySnapshotResult.Loaded(
                        dir,
                        listOf(
                            FileEntrySnapshot(
                                file = File(dir, "ch1.cbz"),
                                absolutePath = File(dir, "ch1.cbz").absolutePath,
                                name = "ch1.cbz",
                                extensionLower = "cbz",
                                isDirectory = false,
                                isFile = true,
                                isHidden = false,
                                lastModified = 1000L,
                                length = 512L,
                            ),
                        ),
                    )
                }
            },
        )

        val gen1 = loader.launchLoad(
            scope = this,
            dir = slowDir,
            onLoading = {},
            onResult = { _, res ->
                if (res is DirectorySnapshotResult.Loaded) publishedDirs += res.dir.name
            },
        )
        slowStarted.await()

        val fastDone = CompletableDeferred<Unit>()
        val gen2 = loader.launchLoad(
            scope = this,
            dir = fastDir,
            onLoading = {},
            onResult = { _, res ->
                if (res is DirectorySnapshotResult.Loaded) publishedDirs += res.dir.name
                fastDone.complete(Unit)
            },
        )
        assertTrue(gen2 > gen1)
        fastDone.await()
        releaseSlow.complete(Unit)
        delay(50L)

        assertTrue(slowCancelled.get(), "切换到新目录后旧的慢目录加载协程必须被取消")
        assertEquals(listOf("fast-local-dir"), publishedDirs, "迟到的旧目录结果不得覆盖新目录")
    }

    @Test
    fun `loadDirectorySnapshot reports inaccessible directory and snapshot sorting uses pure values`() {
        val missingDir = File(System.getProperty("java.io.tmpdir"), "gamanga-missing-${System.nanoTime()}")
        val res = loadDirectorySnapshot(missingDir)
        val inaccessible = assertIs<DirectorySnapshotResult.Inaccessible>(res)
        assertTrue(inaccessible.message.contains(missingDir.name))

        val statCalls = AtomicInteger(0)
        class CountingFile(path: String) : File(path) {
            override fun lastModified(): Long {
                statCalls.incrementAndGet()
                return 0L
            }
            override fun length(): Long {
                statCalls.incrementAndGet()
                return 0L
            }
        }
        val snapshots = listOf(
            FileEntrySnapshot(CountingFile("a.cbz"), "/a.cbz", "a.cbz", "cbz", false, true, false, 100L, 50L),
            FileEntrySnapshot(CountingFile("b.cbz"), "/b.cbz", "b.cbz", "cbz", false, true, false, 300L, 200L),
            FileEntrySnapshot(CountingFile("dir1"), "/dir1", "dir1", "", true, false, false, 50L, 0L),
            FileEntrySnapshot(CountingFile("c.cbz"), "/c.cbz", "c.cbz", "cbz", false, true, false, 200L, 500L),
        )
        val byMod = filterAndSortEntrySnapshots(snapshots, false, setOf("cbz"), "", FileSortOrder.MODIFIED_DESC)
        val bySize = filterAndSortEntrySnapshots(snapshots, false, setOf("cbz"), "", FileSortOrder.SIZE_DESC)
        assertEquals(listOf("dir1", "b.cbz", "c.cbz", "a.cbz"), byMod.map { it.name })
        assertEquals(listOf("dir1", "c.cbz", "b.cbz", "a.cbz"), bySize.map { it.name })
        assertEquals(0, statCalls.get(), "纯值快照排序不得触碰 File.lastModified / File.length 磁盘调用")
    }

    @Test
    fun `collectImportableTargetsAsync discovers archives on IO dispatcher`() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-async-import").toFile()
        try {
            val cbz = File(dir, "book.cbz").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val ignored = File(dir, "note.txt").apply { writeText("ignore") }
            val targets = collectImportableTargetsAsync(listOf(cbz, ignored), ioDispatcher = Dispatchers.IO)
            assertEquals(1, targets.size)
            assertEquals(cbz.toPath().toAbsolutePath().normalize(), targets.single())
        } finally {
            dir.deleteRecursively()
        }
    }
}
