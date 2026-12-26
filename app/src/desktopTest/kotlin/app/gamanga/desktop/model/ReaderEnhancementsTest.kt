package app.gamanga.desktop.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReaderEnhancementsTest {

    @Test
    fun `CropMode maps legacy AUTO preference safely to OFF`() {
        assertEquals(CropMode.OFF, CropMode.of("AUTO"))
        assertEquals(CropMode.OFF, CropMode.of(null))
        assertEquals(CropMode.MANUAL, CropMode.of("MANUAL"))
    }

    @Test
    fun `resolveEffectiveCrop respects OFF and 4-way MANUAL settings with locks`() {
        assertNull(resolveEffectiveCrop(ReaderCropSettings(mode = CropMode.OFF)))
        assertNull(resolveEffectiveCrop(ReaderCropSettings(mode = CropMode.MANUAL)))

        val manual = resolveEffectiveCrop(
            settings = ReaderCropSettings(
                mode = CropMode.MANUAL,
                manualTopPercent = 10,
                manualBottomPercent = 4,
                manualLeftPercent = 6,
                manualRightPercent = 2,
                lockVertical = false,
                lockHorizontal = false,
            ),
        )
        assertNotNull(manual)
        assertEquals(0.06f, manual.left, 0.0001f)
        assertEquals(0.98f, manual.right, 0.0001f)
        assertEquals(0.10f, manual.top, 0.0001f)
        assertEquals(0.96f, manual.bottom, 0.0001f)

        val locked = ReaderCropSettings(
            mode = CropMode.MANUAL,
            manualTopPercent = 8,
            manualBottomPercent = 2,
            manualLeftPercent = 5,
            manualRightPercent = 1,
            lockVertical = true,
            lockHorizontal = true,
        ).normalized()
        assertEquals(8, locked.manualBottomPercent)
        assertEquals(5, locked.manualRightPercent)
    }

    @Test
    fun `detectWebtoonChapter distinguishes tall strips from standard manga pages`() {
        // Standard manga pages (~0.7 ratio)
        assertFalse(detectWebtoonChapter(listOf(0.71f, 0.70f, 0.72f, 1.42f), totalPages = 20))
        // Typical webtoon strips (H/W >= 2.2 => ratio <= 0.45)
        assertTrue(detectWebtoonChapter(listOf(0.38f, 0.40f, 0.42f, 0.70f), totalPages = 15))
        // Single extreme strip (H/W >= 3.0)
        assertTrue(detectWebtoonChapter(listOf(0.28f), totalPages = 5))
        // Too few non-extreme samples
        assertFalse(detectWebtoonChapter(listOf(0.42f, 0.44f), totalPages = 10))
        // Horizontally-sliced PDF webtoon (e.g. Solo Leveling ch.1: cover 0.707 + 118x 640x500 slices 1.28)
        assertTrue(
            detectWebtoonChapter(
                listOf(0.707f, 1.28f, 1.28f, 1.28f, 1.28f, 1.28f),
                totalPages = 119,
            )
        )
        // Sliced webtoon with wider slices + thin remainder strip (e.g. 640x126 => 5.08)
        assertTrue(
            detectWebtoonChapter(
                listOf(0.71f, 1.42f, 1.42f, 1.42f, 5.08f),
                totalPages = 80,
            )
        )
        // Standard double-page spread tankobon (~1.42 ratio, no ultra-thin slices) should NOT trigger
        assertFalse(
            detectWebtoonChapter(
                listOf(1.42f, 1.41f, 1.43f, 1.42f, 1.40f),
                totalPages = 90,
            )
        )
    }

    @Test
    fun `shouldTriggerAutoLibraryScan enforces cooldown and busy guard`() {
        assertTrue(shouldTriggerAutoLibraryScan(lastScanAtMs = 0L, nowMs = 1_000L))
        assertFalse(shouldTriggerAutoLibraryScan(lastScanAtMs = 1_000L, nowMs = 20_000L, cooldownMs = 45_000L))
        assertTrue(shouldTriggerAutoLibraryScan(lastScanAtMs = 1_000L, nowMs = 46_000L, cooldownMs = 45_000L))
        assertFalse(shouldTriggerAutoLibraryScan(lastScanAtMs = 0L, nowMs = 100_000L, isScanning = true))
    }
}
