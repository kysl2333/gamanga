package app.gamanga.desktop.ui.detail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoverFloatDriverTest {

    @Test
    fun `moveTo clamps range and converges cleanly without oscillation`() {
        val driver = CoverFloatDriver()
        driver.moveTo(2.5f, -3f)
        var frames = 0
        while (driver.step(1f / 60f) && frames < 120) {
            frames++
        }
        assertEquals(1f, driver.x, 0.001f)
        assertEquals(-1f, driver.y, 0.001f)
        assertTrue(frames in 10..80, "应在合理帧数内收敛：frames=$frames")
        assertFalse(driver.step(1f / 60f), "收敛后应停止步进")

        driver.reset()
        frames = 0
        while (driver.step(1f / 60f) && frames < 120) {
            frames++
        }
        assertEquals(0f, driver.x, 0.001f)
        assertEquals(0f, driver.y, 0.001f)
    }
}
