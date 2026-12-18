package app.gamanga.desktop.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowsFileAssociationTest {

    @Test
    fun `allowed extensions strictly include comic archives and exclude pdf`() {
        assertTrue(WindowsFileAssociation.isAllowedExtension(".cbz"))
        assertTrue(WindowsFileAssociation.isAllowedExtension(".CBZ"))
        assertTrue(WindowsFileAssociation.isAllowedExtension(".cbr"))
        assertTrue(WindowsFileAssociation.isAllowedExtension(".cb7"))

        assertFalse(WindowsFileAssociation.isAllowedExtension(".pdf"))
        assertFalse(WindowsFileAssociation.isAllowedExtension(".PDF"))
        assertFalse(WindowsFileAssociation.isAllowedExtension(".zip"))
        assertFalse(WindowsFileAssociation.isAllowedExtension(".txt"))
    }

    @Test
    fun `buildOpenCommand quotes executable and placeholder`() {
        val cmd = WindowsFileAssociation.buildOpenCommand("C:\\Program Files\\Gamanga\\Gaaa漫画.exe")
        assertEquals("\"C:\\Program Files\\Gamanga\\Gaaa漫画.exe\" \"%1\"", cmd)
    }

    @Test
    fun `extractCliOpenFilePath skips flags and rejects pdf`() {
        assertNull(WindowsFileAssociation.extractCliOpenFilePath(arrayOf("--minimized", "C:\\manga\\vol1.pdf")))
        assertEquals(
            "D:\\Comics\\Vol 01.cbz",
            WindowsFileAssociation.extractCliOpenFilePath(arrayOf("--flag", "\"D:\\Comics\\Vol 01.cbz\"")),
        )
        assertEquals(
            "D:\\Comics\\Vol 02.CB7",
            WindowsFileAssociation.extractCliOpenFilePath(arrayOf("D:\\Comics\\Vol 02.CB7")),
        )
    }

    @Test
    fun `resolveCliOpenArchivePath normalizes allowed archive and rejects pdf`() {
        assertNull(WindowsFileAssociation.resolveCliOpenArchivePath(arrayOf("C:\\docs\\book.pdf")))
        val resolved = WindowsFileAssociation.resolveCliOpenArchivePath(arrayOf("sample.cbr"))
        assertTrue(resolved != null && resolved.isAbsolute)
        assertTrue(resolved.toString().lowercase().endsWith(".cbr"))
    }

    @Test
    fun `invokeShellChangeNotify matches void FFM MethodHandle descriptor without type error`() {
        val captured = mutableListOf<Any?>()
        val recorder = object {
            @Suppress("unused")
            fun record(
                eventId: Int,
                flags: Int,
                item1: java.lang.foreign.MemorySegment,
                item2: java.lang.foreign.MemorySegment,
            ) {
                captured.add(eventId)
                captured.add(flags)
                captured.add(item1)
                captured.add(item2)
            }
        }
        val mt = java.lang.invoke.MethodType.methodType(
            Void.TYPE,
            java.lang.Integer.TYPE,
            java.lang.Integer.TYPE,
            java.lang.foreign.MemorySegment::class.java,
            java.lang.foreign.MemorySegment::class.java,
        )
        val handle = java.lang.invoke.MethodHandles.lookup()
            .findVirtual(recorder::class.java, "record", mt)
            .bindTo(recorder)

        Win32FfmInterop.invokeShellChangeNotify(handle)
        assertEquals(4, captured.size)
        assertEquals(0x08000000, captured[0])
        assertEquals(0x0000, captured[1])
        assertEquals(java.lang.foreign.MemorySegment.NULL, captured[2])
        assertEquals(java.lang.foreign.MemorySegment.NULL, captured[3])
    }
}
