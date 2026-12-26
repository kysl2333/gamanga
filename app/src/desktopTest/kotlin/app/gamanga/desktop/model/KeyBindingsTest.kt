package app.gamanga.desktop.model

import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.data.LibraryRepository
import java.awt.Button
import java.awt.event.InputEvent
import java.awt.event.KeyEvent as AwtKeyEvent
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class KeyBindingsTest {

    @Suppress("DEPRECATION")
    private fun awtPress(keyCode: Int, modifiers: Int = 0): AwtKeyEvent = AwtKeyEvent(
        Button(),
        AwtKeyEvent.KEY_PRESSED,
        System.currentTimeMillis(),
        modifiers,
        keyCode,
        AwtKeyEvent.CHAR_UNDEFINED,
    )

    @Test
    fun `key stroke encodes decodes and formats display label`() {
        val spec = KeyStrokeSpec("H", ctrl = true, shift = true)
        assertEquals("CTRL+SHIFT+H", spec.encode())
        assertEquals("Ctrl + Shift + H", spec.displayLabel())
        assertEquals(spec, KeyStrokeSpec.decode("ctrl+shift+h"))

        assertEquals("空格", KeyStrokeSpec("SPACE").displayLabel())
        assertEquals("→", KeyStrokeSpec("RIGHT").displayLabel())
        assertEquals("[", KeyStrokeSpec("BRACKET_LEFT").displayLabel())
        assertNull(KeyStrokeSpec.decode("UNKNOWN_KEY_XYZ"))
        assertNull(KeyStrokeSpec.decode(""))
    }

    @Test
    fun `findShortcutConflict detects duplicate binding across different actions`() {
        val bindings = ShortcutAction.entries.associateWith { it.defaultStroke }
        val conflict = findShortcutConflict(
            bindings = bindings,
            target = ShortcutAction.SCREENSHOT,
            candidate = KeyStrokeSpec("B"),
        )
        assertEquals(ShortcutAction.TOGGLE_BOOKMARK, conflict)
        assertNull(
            findShortcutConflict(
                bindings = bindings,
                target = ShortcutAction.TOGGLE_BOOKMARK,
                candidate = KeyStrokeSpec("B"),
            )
        )
        assertNull(
            findShortcutConflict(
                bindings = bindings,
                target = ShortcutAction.SCREENSHOT,
                candidate = KeyStrokeSpec("K", ctrl = true),
            )
        )
    }

    @Test
    fun `shortcut store persists updates prevents conflicts and resets defaults`() {
        val dir = Files.createTempDirectory("gamanga-keys-test")
        try {
            val db = GamangaDatabaseFactory.create(dir.resolve("test.db"))
            val repo = LibraryRepository(db)
            ShortcutStore.loadFrom(repo)

            val conflict = ShortcutStore.update(ShortcutAction.SCREENSHOT, KeyStrokeSpec("B"), repo)
            assertEquals(ShortcutAction.TOGGLE_BOOKMARK, conflict)
            assertEquals(ShortcutAction.SCREENSHOT.defaultStroke, ShortcutStore.strokeOf(ShortcutAction.SCREENSHOT))

            val custom = KeyStrokeSpec("K", ctrl = true)
            assertNull(ShortcutStore.update(ShortcutAction.SCREENSHOT, custom, repo))
            assertEquals(custom, ShortcutStore.strokeOf(ShortcutAction.SCREENSHOT))

            ShortcutStore.resetDefaults(repo)
            assertEquals(ShortcutAction.SCREENSHOT.defaultStroke, ShortcutStore.strokeOf(ShortcutAction.SCREENSHOT))
            assertNotNull(KeyStrokeSpec.decode(ShortcutAction.BOSS_KEY.defaultStroke.encode()))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `tray hide action uses updated copy and awt matching works immediately after update`() {
        assertEquals("隐藏到托盘", ShortcutAction.BOSS_KEY.label)
        assertFalse(ShortcutAction.BOSS_KEY.label.contains("老板键"))

        val dir = Files.createTempDirectory("gamanga-awt-keys-test")
        try {
            val db = GamangaDatabaseFactory.create(dir.resolve("test.db"))
            val repo = LibraryRepository(db)
            ShortcutStore.loadFrom(repo)

            assertEquals(
                ShortcutAction.BOSS_KEY,
                ShortcutStore.matchAwt(
                    awtPress(AwtKeyEvent.VK_H, InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK),
                ),
            )
            assertEquals(ShortcutAction.PREV_CHAPTER, ShortcutStore.matchAwt(awtPress(AwtKeyEvent.VK_OPEN_BRACKET)))
            assertEquals(ShortcutAction.SPREAD_SHIFT_PREV, ShortcutStore.matchAwt(awtPress(AwtKeyEvent.VK_COMMA)))
            assertEquals(ShortcutAction.SPREAD_SHIFT_NEXT, ShortcutStore.matchAwt(awtPress(AwtKeyEvent.VK_PERIOD)))
            assertEquals(ShortcutAction.TOGGLE_AUTO_SCROLL, ShortcutStore.matchAwt(awtPress(AwtKeyEvent.VK_SPACE)))
            assertEquals(ShortcutAction.TOGGLE_FULLSCREEN, ShortcutStore.matchAwt(awtPress(AwtKeyEvent.VK_F11)))
            assertNull(keyStrokeFromAwtEvent(awtPress(AwtKeyEvent.VK_ESCAPE)))
            assertNull(keyStrokeFromAwtEvent(awtPress(AwtKeyEvent.VK_CONTROL)))
            assertNull(keyStrokeFromAwtEvent(awtPress(AwtKeyEvent.VK_SHIFT)))

            val customTray = KeyStrokeSpec("M", ctrl = true, alt = true)
            assertNull(ShortcutStore.update(ShortcutAction.BOSS_KEY, customTray, repo))
            assertNull(
                ShortcutStore.matchAwt(
                    awtPress(AwtKeyEvent.VK_H, InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK),
                ),
            )
            assertEquals(
                ShortcutAction.BOSS_KEY,
                ShortcutStore.matchAwt(
                    awtPress(AwtKeyEvent.VK_M, InputEvent.CTRL_DOWN_MASK or InputEvent.ALT_DOWN_MASK),
                ),
            )
            ShortcutStore.resetDefaults(repo)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
