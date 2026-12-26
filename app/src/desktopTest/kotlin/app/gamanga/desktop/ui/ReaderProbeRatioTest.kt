package app.gamanga.desktop.ui

import androidx.compose.ui.graphics.ImageBitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReaderProbeRatioTest {

    @Test
    fun `tiled payload computes full page aspect ratio instead of first slice`() {
        val tiles = listOf(
            ImageBitmap(800, 2048),
            ImageBitmap(800, 2048),
            ImageBitmap(800, 2048),
            ImageBitmap(800, 2048),
            ImageBitmap(800, 2048),
        )
        val payload = PageBitmapPayload(tiles)

        assertEquals(800, payload.totalWidth)
        assertEquals(10240, payload.totalHeight)
        val primaryRatio = payload.primary.width.toFloat() / payload.primary.height
        val fullRatio = assertNotNull(payload.fullAspectRatio)
        assertEquals(800f / 10240f, fullRatio, 1e-5f)
        assertTrue(fullRatio < primaryRatio / 4f)

        val probed = assertNotNull(resolveProbedPageRatio(payload.totalWidth, payload.totalHeight, currentLearnedRatio = 0f))
        assertEquals(fullRatio, probed.fullRatio, 1e-5f)
        assertTrue(probed.isUltraTallWebtoon)
        assertNull(probed.placeholderRatioToLearn, "极长条漫比例不应污染通用章节占位比例")
    }

    @Test
    fun `moderately tall tiled webtoon updates both full ratio and general placeholder ratio`() {
        val tileDimensions = listOf(800 to 2048, 800 to 1152)
        val fullRatio = assertNotNull(computeTiledFullPageAspectRatio(tileDimensions))
        assertEquals(800f / 3200f, fullRatio, 1e-5f)

        val probed = assertNotNull(resolveProbedPageRatio(800, 3200, currentLearnedRatio = 0f))
        assertEquals(0.25f, probed.fullRatio, 1e-5f)
        assertFalse(probed.isUltraTallWebtoon)
        assertEquals(0.25f, assertNotNull(probed.placeholderRatioToLearn), 1e-5f)
    }

    @Test
    fun `stable learned ratio within three percent threshold is not rewritten`() {
        val probed = assertNotNull(resolveProbedPageRatio(700, 1000, currentLearnedRatio = 0.71f))
        assertEquals(0.7f, probed.fullRatio, 1e-5f)
        assertFalse(probed.isUltraTallWebtoon)
        assertNull(probed.placeholderRatioToLearn)

        val shifted = assertNotNull(resolveProbedPageRatio(700, 1000, currentLearnedRatio = 0.65f))
        assertEquals(0.7f, assertNotNull(shifted.placeholderRatioToLearn), 1e-5f)
    }

    @Test
    fun `invalid non positive dimensions return null`() {
        assertNull(computeFullPageAspectRatio(0, 1000))
        assertNull(computeFullPageAspectRatio(800, 0))
        assertNull(resolveProbedPageRatio(0, 0, currentLearnedRatio = 0f))
    }
}
