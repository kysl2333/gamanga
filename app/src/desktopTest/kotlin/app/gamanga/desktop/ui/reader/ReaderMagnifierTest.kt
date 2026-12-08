package app.gamanga.desktop.ui.reader

import androidx.compose.ui.geometry.Offset
import org.junit.Test
import kotlin.test.assertEquals

class ReaderMagnifierTest {

    @Test
    fun `keeps pointer center inside comfortable viewport bounds`() {
        val center = computeMagnifierCenter(
            pointer = Offset(400f, 300f),
            viewportWidth = 800f,
            viewportHeight = 600f,
            lensRadius = 110f,
            margin = 12f,
        )
        assertEquals(400f, center.x, 1e-3f)
        assertEquals(300f, center.y, 1e-3f)
    }

    @Test
    fun `clamps lens center to all four viewport edges`() {
        val topLeft = computeMagnifierCenter(
            pointer = Offset(10f, 5f),
            viewportWidth = 800f,
            viewportHeight = 600f,
            lensRadius = 110f,
            margin = 12f,
        )
        assertEquals(122f, topLeft.x, 1e-3f)
        assertEquals(122f, topLeft.y, 1e-3f)

        val bottomRight = computeMagnifierCenter(
            pointer = Offset(795f, 595f),
            viewportWidth = 800f,
            viewportHeight = 600f,
            lensRadius = 110f,
            margin = 12f,
        )
        assertEquals(678f, bottomRight.x, 1e-3f)
        assertEquals(478f, bottomRight.y, 1e-3f)
    }

    @Test
    fun `falls back to viewport center when viewport is narrower than lens`() {
        val center = computeMagnifierCenter(
            pointer = Offset(20f, 15f),
            viewportWidth = 180f,
            viewportHeight = 140f,
            lensRadius = 110f,
            margin = 12f,
        )
        assertEquals(90f, center.x, 1e-3f)
        assertEquals(70f, center.y, 1e-3f)
    }
}
