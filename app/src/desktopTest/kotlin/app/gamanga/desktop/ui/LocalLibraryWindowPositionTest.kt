package app.gamanga.desktop.ui

import app.gamanga.desktop.ui.local.computeAnchoredWindowPosition
import java.awt.Rectangle
import kotlin.test.Test
import kotlin.test.assertEquals

class LocalLibraryWindowPositionTest {

    @Test
    fun centersOverAnchorWindowOnPrimaryMonitor() {
        val anchor = Rectangle(100, 80, 1280, 840)
        val workArea = Rectangle(0, 0, 1920, 1040)
        val (x, y) = computeAnchoredWindowPosition(
            anchorBounds = anchor,
            workArea = workArea,
            windowWidth = 1040,
            windowHeight = 720,
        )
        assertEquals(220, x)
        assertEquals(140, y)
    }

    @Test
    fun centersOverAnchorWindowOnLeftSecondaryMonitorWithNegativeCoordinates() {
        val anchor = Rectangle(-1700, 120, 1280, 840)
        val workArea = Rectangle(-1920, 0, 1920, 1040)
        val (x, y) = computeAnchoredWindowPosition(
            anchorBounds = anchor,
            workArea = workArea,
            windowWidth = 1040,
            windowHeight = 720,
        )
        assertEquals(-1580, x)
        assertEquals(180, y)
    }

    @Test
    fun clampsPositionInsideMonitorWorkAreaWhenAnchorNearEdge() {
        val anchor = Rectangle(1500, 700, 800, 600)
        val workArea = Rectangle(0, 0, 1920, 1040)
        val (x, y) = computeAnchoredWindowPosition(
            anchorBounds = anchor,
            workArea = workArea,
            windowWidth = 1040,
            windowHeight = 720,
        )
        assertEquals(880, x)
        assertEquals(320, y)
    }

    @Test
    fun fallsBackToWorkAreaCenterWhenAnchorMissing() {
        val workArea = Rectangle(0, 0, 1920, 1040)
        val (x, y) = computeAnchoredWindowPosition(
            anchorBounds = null,
            workArea = workArea,
            windowWidth = 1040,
            windowHeight = 720,
        )
        assertEquals(440, x)
        assertEquals(160, y)
    }
}
