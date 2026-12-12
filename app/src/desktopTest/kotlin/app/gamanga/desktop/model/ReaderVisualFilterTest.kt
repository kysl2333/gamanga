package app.gamanga.desktop.model

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReaderVisualFilterTest {

    @Test
    fun `default appearance returns null matrix`() {
        assertNull(buildColorMatrixValues(ReaderVisualSettings()))
        assertNull(
            buildColorMatrixValues(
                ReaderVisualSettings(
                    bgPreset = ReaderBgPreset.WARM,
                    filterPreset = ReaderFilterPreset.NONE,
                    brightness = 1f,
                    contrast = 1f,
                )
            )
        )
    }

    @Test
    fun `warm filter attenuates green and blue channels without offset`() {
        val m = assertNotNull(
            buildColorMatrixValues(ReaderVisualSettings(filterPreset = ReaderFilterPreset.WARM))
        )
        assertEquals(20, m.size)
        assertEquals(1f, m[0], 1e-4f)
        assertEquals(0.985f, m[6], 1e-4f)
        assertEquals(0.945f, m[12], 1e-4f)
        assertEquals(0f, m[4], 1e-4f)
        assertEquals(0f, m[9], 1e-4f)
        assertEquals(0f, m[14], 1e-4f)
    }

    @Test
    fun `invert filter negates RGB diagonals with 255 offset`() {
        val m = assertNotNull(
            buildColorMatrixValues(ReaderVisualSettings(filterPreset = ReaderFilterPreset.INVERT))
        )
        assertEquals(-1f, m[0], 1e-4f)
        assertEquals(-1f, m[6], 1e-4f)
        assertEquals(-1f, m[12], 1e-4f)
        assertEquals(255f, m[4], 1e-4f)
        assertEquals(255f, m[9], 1e-4f)
        assertEquals(255f, m[14], 1e-4f)
        assertEquals(1f, m[18], 1e-4f)
    }

    @Test
    fun `brightness and contrast combine and clamp out of range values`() {
        val m = assertNotNull(
            buildColorMatrixValues(
                ReaderVisualSettings(
                    brightness = 5f,
                    contrast = -2f,
                )
            )
        )
        val expectedScale = ReaderVisualSettings.BRIGHTNESS_MAX * ReaderVisualSettings.CONTRAST_MIN
        val expectedOffset = 128f * ReaderVisualSettings.BRIGHTNESS_MAX * (1f - ReaderVisualSettings.CONTRAST_MIN)
        assertEquals(expectedScale, m[0], 1e-4f)
        assertEquals(expectedOffset, m[4], 1e-3f)
    }

    @Test
    fun `background presets exclude dark, include white, and map legacy DARK to eye care`() {
        assertEquals(
            listOf(ReaderBgPreset.EYE_CARE, ReaderBgPreset.OLED, ReaderBgPreset.WARM, ReaderBgPreset.WHITE),
            ReaderBgPreset.entries,
        )
        assertEquals(listOf("护眼灰", "纯黑", "暖纸", "白色"), ReaderBgPreset.entries.map { it.label })
        assertEquals(ReaderBgPreset.EYE_CARE, ReaderBgPreset.of("DARK"))
        assertEquals(ReaderBgPreset.WHITE, ReaderBgPreset.of("WHITE"))
        assertFalse(ReaderBgPreset.EYE_CARE.isLight)
        assertFalse(ReaderBgPreset.OLED.isLight)
        assertTrue(ReaderBgPreset.WARM.isLight)
        assertTrue(ReaderBgPreset.WHITE.isLight)
        assertTrue(ReaderVisualSettings().isDefaultAppearance)
        assertFalse(ReaderVisualSettings(bgPreset = ReaderBgPreset.WHITE).isDefaultAppearance)
    }
}
