package app.gamanga.desktop.model

import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.backup.SettingsConfigCodec
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReaderHudConfigTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `default hud keeps all toolbar buttons visible and seek thumbnail enabled`() {
        val defaults = ReaderHudSettings()
        assertTrue(defaults.showSeekBar)
        assertTrue(defaults.showSeekThumbnail)
        assertEquals(ReaderToolbarButton.entries, defaults.buttonOrder)
        assertTrue(defaults.hiddenButtons.isEmpty())
        assertEquals(ReaderToolbarButton.entries.size, defaults.visibleCount())
        assertTrue(defaults.isDefaultToolbar())
        ReaderToolbarButton.entries.forEach { btn ->
            assertTrue(defaults.isVisible(btn))
        }
    }

    @Test
    fun `toc cannot be hidden while other buttons toggle and drag reorder cleanly`() {
        var hud = ReaderHudSettings()
        hud = hud.toggleButton(ReaderToolbarButton.TOC)
        assertTrue(hud.isVisible(ReaderToolbarButton.TOC))

        hud = hud.toggleButton(ReaderToolbarButton.BOOKMARK)
        assertFalse(hud.isVisible(ReaderToolbarButton.BOOKMARK))
        assertEquals(4, hud.visibleCount())

        hud = hud.moveButton(0, 3)
        assertEquals(
            listOf(
                ReaderToolbarButton.BOOKMARK,
                ReaderToolbarButton.SCREENSHOT,
                ReaderToolbarButton.AI,
                ReaderToolbarButton.TOC,
                ReaderToolbarButton.AUTO_SCROLL,
            ),
            hud.buttonOrder,
        )
        assertFalse(hud.isDefaultToolbar())

        // 越界下标保持不变
        assertEquals(hud, hud.moveButton(-1, 2))
        assertEquals(hud, hud.moveButton(0, 99))
    }

    @Test
    fun `decode fills missing entries and persists across repository and settings json`() {
        val decodedOrder = ReaderHudSettings.decodeOrder("ai,toc,unknown_item,ai")
        assertEquals(
            listOf(
                ReaderToolbarButton.AI,
                ReaderToolbarButton.TOC,
                ReaderToolbarButton.BOOKMARK,
                ReaderToolbarButton.SCREENSHOT,
                ReaderToolbarButton.AUTO_SCROLL,
            ),
            decodedOrder,
        )
        val decodedHidden = ReaderHudSettings.decodeHidden("toc,screenshot,unknown")
        assertEquals(setOf(ReaderToolbarButton.SCREENSHOT), decodedHidden)

        val db = GamangaDatabaseFactory.create(temp.newFile("hud.db").toPath())
        val repo = LibraryRepository(db)
        ReaderHudStore.loadFrom(repo)
        ReaderHudStore.update(repo) {
            it.copy(showSeekBar = false, showSeekThumbnail = false)
                .toggleButton(ReaderToolbarButton.AI)
                .moveButton(4, 1)
        }
        val exported = SettingsConfigCodec.exportFromRepository(repo)

        val db2 = GamangaDatabaseFactory.create(temp.newFile("hud2.db").toPath())
        val repo2 = LibraryRepository(db2)
        val report = SettingsConfigCodec.importToRepository(repo2, exported)
        assertTrue(report.appliedCount >= 4)
        val restored = ReaderHudStore.current()
        assertFalse(restored.showSeekBar)
        assertFalse(restored.showSeekThumbnail)
        assertFalse(restored.isVisible(ReaderToolbarButton.AI))
        assertEquals(ReaderToolbarButton.AUTO_SCROLL, restored.buttonOrder[1])
        assertTrue(restored.isVisible(ReaderToolbarButton.TOC))
    }
}
