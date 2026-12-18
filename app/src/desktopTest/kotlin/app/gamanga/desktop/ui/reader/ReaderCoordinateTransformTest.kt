package app.gamanga.desktop.ui.reader

import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Rect
import app.gamanga.desktop.model.CropRect
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReaderCoordinateTransformTest {

    private fun assertNear(expected: Float, actual: Float, tol: Float = 1e-4f) {
        assertTrue(
            abs(expected - actual) <= tol,
            "Expected $expected ± $tol, got $actual",
        )
    }

    @Test
    fun rotationAndCropForwardInverseRoundTripAcrossAllAngles() {
        val crop = CropRect(left = 0.1f, top = 0.15f, right = 0.85f, bottom = 0.9f)
        val originalBubble = CropRect(left = 0.25f, top = 0.3f, right = 0.55f, bottom = 0.65f)

        listOf(0, 90, 180, 270, -90, 450).forEach { angle ->
            val displayed = ReaderCoordinateTransform.originalRectToDisplay(
                rect = originalBubble,
                crop = crop,
                rotationDegrees = angle,
            )
            assertNotNull(displayed, "Expected non-null displayed rect at angle=$angle")

            val recovered = ReaderCoordinateTransform.displayRectToOriginal(
                displayRect = displayed,
                crop = crop,
                rotationDegrees = angle,
            )
            assertNear(originalBubble.left, recovered.left)
            assertNear(originalBubble.top, recovered.top)
            assertNear(originalBubble.right, recovered.right)
            assertNear(originalBubble.bottom, recovered.bottom)
        }
    }

    @Test
    fun selectionWithZoomAndViewportClippingMapsBackToOriginalCrop() {
        // 模拟放大平移后内容矩形远大于视口，且左侧与顶部均超出视口边界
        val contentRect = Rect(left = -200f, top = -100f, right = 1800f, bottom = 1900f)
        val visibleRect = Rect(left = 0f, top = 0f, right = 1000f, bottom = 800f)
        val pageBounds = mapOf(2 to PageCoordinateBounds(contentRect = contentRect, visibleRect = visibleRect))

        // 用户拖框超出视口左边界（-50..400, 100..500），应先裁剪到可见区 [0..400, 100..500]
        // 对应显示归一化矩形：dx = [0.10, 0.30], dy = [0.10, 0.30]
        val selection = Rect(left = -50f, top = 100f, right = 400f, bottom = 500f)
        val crop = CropRect(left = 0.05f, top = 0.1f, right = 0.95f, bottom = 0.9f)

        val result = ReaderCoordinateTransform.resolveSelectionToOriginalCrop(
            selectionInViewport = selection,
            pageBoundsMap = pageBounds,
            fallbackPageIndex = 0,
            viewportSize = visibleRect,
            crop = crop,
            rotationDegrees = 90,
        )
        assertNotNull(result)
        val (pageIdx, originalCrop) = result
        assertEquals(2, pageIdx)

        // 再用同一正变换映射回显示坐标系，应精准落回 dx=[0.10, 0.30], dy=[0.10, 0.30]
        val roundTripDisplay = ReaderCoordinateTransform.originalRectToDisplay(
            rect = originalCrop,
            crop = crop,
            rotationDegrees = 90,
        )
        assertNotNull(roundTripDisplay)
        assertNear(0.10f, roundTripDisplay.left)
        assertNear(0.10f, roundTripDisplay.top)
        assertNear(0.30f, roundTripDisplay.right)
        assertNear(0.30f, roundTripDisplay.bottom)
    }

    @Test
    fun doublePageSelectionPicksMaxVisibleOverlapAndAlignmentFittedRect() {
        val leftSlot = Rect(left = 0f, top = 0f, right = 500f, bottom = 800f)
        val rightSlot = Rect(left = 500f, top = 0f, right = 1000f, bottom = 800f)
        val aspect = 0.5f // fitW = 400
        val leftFitted = computeFittedContentRect(leftSlot, aspect, Alignment.CenterEnd)
        val rightFitted = computeFittedContentRect(rightSlot, aspect, Alignment.CenterStart)

        assertEquals(Rect(100f, 0f, 500f, 800f), leftFitted)
        assertEquals(Rect(500f, 0f, 900f, 800f), rightFitted)

        val boundsMap = mapOf(
            0 to PageCoordinateBounds(leftFitted, leftFitted),
            1 to PageCoordinateBounds(rightFitted, rightFitted),
        )
        // 跨中缝框选，右页重叠面积更大（490..700 中右页占 200px，左页占 10px）
        val selection = Rect(left = 490f, top = 200f, right = 700f, bottom = 600f)
        val result = ReaderCoordinateTransform.resolveSelectionToOriginalCrop(
            selectionInViewport = selection,
            pageBoundsMap = boundsMap,
            fallbackPageIndex = 0,
            viewportSize = Rect(0f, 0f, 1000f, 800f),
        )
        assertNotNull(result)
        assertEquals(1, result.first)
        assertNear(0.0f, result.second.left)
        assertNear(0.25f, result.second.top)
        assertNear(0.5f, result.second.right)
        assertNear(0.75f, result.second.bottom)
    }

    @Test
    fun bubbleOutsideCropReturnsNullAndDpiScalingIsInvariant() {
        val crop = CropRect(left = 0.2f, top = 0.2f, right = 0.8f, bottom = 0.8f)
        val outsideBubble = CropRect(left = 0.02f, top = 0.02f, right = 0.15f, bottom = 0.15f)
        assertNull(ReaderCoordinateTransform.originalRectToDisplay(outsideBubble, crop = crop, rotationDegrees = 180))

        // 100% 与 200% DPI 缩放下，同比例坐标逆变换应得到完全一致的归一化原图区域
        val res1x = ReaderCoordinateTransform.resolveSelectionToOriginalCrop(
            selectionInViewport = Rect(200f, 150f, 600f, 450f),
            pageBoundsMap = mapOf(0 to PageCoordinateBounds(Rect(100f, 50f, 900f, 850f))),
            fallbackPageIndex = 0,
            viewportSize = Rect(0f, 0f, 1000f, 900f),
            crop = crop,
            rotationDegrees = 270,
        )
        val res2x = ReaderCoordinateTransform.resolveSelectionToOriginalCrop(
            selectionInViewport = Rect(400f, 300f, 1200f, 900f),
            pageBoundsMap = mapOf(0 to PageCoordinateBounds(Rect(200f, 100f, 1800f, 1700f))),
            fallbackPageIndex = 0,
            viewportSize = Rect(0f, 0f, 2000f, 1800f),
            crop = crop,
            rotationDegrees = 270,
        )
        assertNotNull(res1x)
        assertNotNull(res2x)
        assertNear(res1x.second.left, res2x.second.left)
        assertNear(res1x.second.top, res2x.second.top)
        assertNear(res1x.second.right, res2x.second.right)
        assertNear(res1x.second.bottom, res2x.second.bottom)
    }
}
