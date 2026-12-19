package app.gamanga.desktop.ui.detail

import androidx.compose.ui.geometry.Offset
import app.gamanga.desktop.ui.theme.Tokens
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DetailCoverPreviewMathTest {

    @Test
    fun fitSizePreservesAspectRatioInsideBounds() {
        val (w, h) = CoverPreviewTransform.fitSize(
            imageWidth = 600f,
            imageHeight = 800f,
            maxWidth = 1000f,
            maxHeight = 600f,
        )
        assertEquals(450f, w, 0.01f)
        assertEquals(600f, h, 0.01f)
    }

    @Test
    fun fitSizeHandlesZeroAndNegativeInputsSafely() {
        val (w1, h1) = CoverPreviewTransform.fitSize(0f, 800f, 1000f, 600f)
        assertEquals(1000f, w1, 0.01f)
        assertEquals(600f, h1, 0.01f)
        val (w2, h2) = CoverPreviewTransform.fitSize(600f, 800f, -10f, -20f)
        assertEquals(0f, w2, 0.01f)
        assertEquals(0f, h2, 0.01f)
    }

    @Test
    fun clampOffsetAllowsFreeDragAt100PercentScale() {
        val clamped = CoverPreviewTransform.clampOffset(
            offset = Offset(180f, -120f),
            scale = CoverPreviewTransform.MIN_SCALE,
            fitWidth = 400f,
            fitHeight = 600f,
            viewportWidth = 1000f,
            viewportHeight = 800f,
        )
        assertEquals(180f, clamped.x, 0.01f)
        assertEquals(-120f, clamped.y, 0.01f)

        val overDragged = CoverPreviewTransform.clampOffset(
            offset = Offset(900f, -900f),
            scale = CoverPreviewTransform.MIN_SCALE,
            fitWidth = 400f,
            fitHeight = 600f,
            viewportWidth = 1000f,
            viewportHeight = 800f,
        )
        // X: max(-300, 300, 140) = 300; Y: max(-100, 100, 210) = 210
        assertEquals(300f, overDragged.x, 0.01f)
        assertEquals(-210f, overDragged.y, 0.01f)
    }

    @Test
    fun clampOffsetAllowsFreeDragWithinViewportAndBoundsOverflowedAxis() {
        val clamped = CoverPreviewTransform.clampOffset(
            offset = Offset(500f, -500f),
            scale = 2f,
            fitWidth = 400f,
            fitHeight = 600f,
            viewportWidth = 1000f,
            viewportHeight = 800f,
        )
        // 400 * 2 = 800 <= 1000 -> 允许在视口内自由拖动，且保证至少 35% 画面可见：max(100, 280) = 280
        assertEquals(280f, clamped.x, 0.01f)
        // 600 * 2 = 1200 > 800 -> Y 轴可平移 (1200 - 800) / 2 = 200 vs 800 * 0.35 = 280 -> 280
        assertEquals(-280f, clamped.y, 0.01f)
    }

    @Test
    fun clampOffsetReclampsAfterWindowShrink() {
        // 窗口从 1000x800 缩小为 600x500 后，偏移应按新视口边界重新钳制
        val reclamped = CoverPreviewTransform.clampOffset(
            offset = Offset(900f, -900f),
            scale = 2f,
            fitWidth = 400f,
            fitHeight = 500f,
            viewportWidth = 600f,
            viewportHeight = 500f,
        )
        // X: max(100, -100, 210) = 210; Y: max(250, -250, 175) = 250
        assertEquals(210f, reclamped.x, 0.01f)
        assertEquals(-250f, reclamped.y, 0.01f)
    }

    @Test
    fun zoomAroundAnchorKeepsAnchorPointFixedWhenNotClamped() {
        val center = Offset(500f, 400f)
        val anchor = Offset(580f, 460f)
        val (newScale, newOffset) = CoverPreviewTransform.zoomAroundAnchor(
            currentScale = 1f,
            currentOffset = Offset.Zero,
            targetScale = 3f,
            anchorInViewport = anchor,
            viewportCenter = center,
            fitWidth = 600f,
            fitHeight = 800f,
            viewportWidth = 1000f,
            viewportHeight = 800f,
        )
        assertEquals(3f, newScale, 0.001f)
        assertEquals(-160f, newOffset.x, 0.01f)
        assertEquals(-120f, newOffset.y, 0.01f)
    }

    @Test
    fun zoomClampsToMaxScaleAndSnapsBelowMin() {
        val (maxScale, _) = CoverPreviewTransform.zoomAroundAnchor(
            currentScale = 3f,
            currentOffset = Offset.Zero,
            targetScale = 12f,
            anchorInViewport = Offset(500f, 400f),
            viewportCenter = Offset(500f, 400f),
            fitWidth = 600f,
            fitHeight = 800f,
            viewportWidth = 1000f,
            viewportHeight = 800f,
        )
        assertEquals(CoverPreviewTransform.MAX_SCALE, maxScale, 0.001f)

        val (minScale, minOffset) = CoverPreviewTransform.zoomAroundAnchor(
            currentScale = 2f,
            currentOffset = Offset(120f, -80f),
            targetScale = 0.8f,
            anchorInViewport = Offset(600f, 400f),
            viewportCenter = Offset(500f, 400f),
            fitWidth = 600f,
            fitHeight = 800f,
            viewportWidth = 1000f,
            viewportHeight = 800f,
        )
        assertEquals(CoverPreviewTransform.MIN_SCALE, minScale, 0.001f)
        assertEquals(Offset.Zero, minOffset)
    }

    @Test
    fun isPointInsideImageTracksScaleAndOffset() {
        val center = Offset(500f, 400f)
        assertTrue(
            CoverPreviewTransform.isPointInsideImage(
                pointInViewport = Offset(600f, 400f),
                viewportCenter = center,
                offset = Offset(100f, 0f),
                scale = 2f,
                fitWidth = 200f,
                fitHeight = 300f,
            )
        )
        assertFalse(
            CoverPreviewTransform.isPointInsideImage(
                pointInViewport = Offset(50f, 50f),
                viewportCenter = center,
                offset = Offset.Zero,
                scale = 1f,
                fitWidth = 200f,
                fitHeight = 300f,
            )
        )
    }

    @Test
    fun popoverMotionFactoriesProduceValidTransitionsForBothModes() {
        assertTrue(Tokens.Motion.popoverEnter(reduced = false) != Tokens.Motion.popoverEnter(reduced = true))
        assertTrue(Tokens.Motion.popoverExit(reduced = false) != Tokens.Motion.popoverExit(reduced = true))
    }
}
