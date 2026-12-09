package app.gamanga.desktop.ui.common

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
