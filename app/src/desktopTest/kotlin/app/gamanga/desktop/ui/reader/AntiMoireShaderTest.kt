package app.gamanga.desktop.ui.reader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AntiMoireShaderTest {

    @Test
    fun `shouldApplyAntiMoire triggers only when enabled without upscale and below scale threshold`() {
        assertTrue(shouldApplyAntiMoire(enabled = true, upscaleActive = false, renderScale = 0.50f))
        assertTrue(shouldApplyAntiMoire(enabled = true, upscaleActive = false, renderScale = 0.74f))

        assertFalse(shouldApplyAntiMoire(enabled = true, upscaleActive = false, renderScale = 0.75f))
        assertFalse(shouldApplyAntiMoire(enabled = true, upscaleActive = false, renderScale = 1.00f))
        assertFalse(shouldApplyAntiMoire(enabled = false, upscaleActive = false, renderScale = 0.50f))
        assertFalse(shouldApplyAntiMoire(enabled = true, upscaleActive = true, renderScale = 0.50f))
        assertTrue(shouldApplyAntiMoire(enabled = true, upscaleActive = true, renderScale = 0.50f, forceWithUpscale = true))
        assertFalse(shouldApplyAntiMoire(enabled = false, upscaleActive = true, renderScale = 0.50f, forceWithUpscale = true))
        assertFalse(shouldApplyAntiMoire(enabled = true, upscaleActive = false, renderScale = 0f))
    }

    @Test
    fun `computeAntiMoireTapRadiusPx scales inversely within safe bounds`() {
        assertEquals(0f, computeAntiMoireTapRadiusPx(0.75f))
        assertEquals(0f, computeAntiMoireTapRadiusPx(1.20f))

        val r70 = computeAntiMoireTapRadiusPx(0.70f)
        val r50 = computeAntiMoireTapRadiusPx(0.50f)
        val r25 = computeAntiMoireTapRadiusPx(0.25f)
        assertTrue(r70 in 0.45f..0.75f)
        assertTrue(r50 > r70)
        assertTrue(r25 > r50)
        assertTrue(r25 <= 2.2f)
    }
}
