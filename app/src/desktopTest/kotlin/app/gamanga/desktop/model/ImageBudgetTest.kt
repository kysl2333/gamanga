package app.gamanga.desktop.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 图片解码内存预算测试：只对极端超限尺寸缩放，正常页面保持原像素，超长条漫按纵向切片保留清晰度。
 */
class ImageBudgetTest {

    @Test
    fun `normal scanned page is untouched`() {
        val size = decodeTargetSize(3000, 4000)
        assertEquals(3000, size.width)
        assertEquals(4000, size.height)
    }

    @Test
    fun `4k screenshot is untouched`() {
        val size = decodeTargetSize(3840, 2160)
        assertEquals(3840, size.width)
        assertEquals(2160, size.height)
    }

    @Test
    fun `ultra long strip is capped by long side`() {
        val size = decodeTargetSize(800, 20000)
        assertEquals(6144, size.height)
        assertEquals(245, size.width)
    }

    @Test
    fun `huge square is capped by pixels`() {
        val size = decodeTargetSize(8000, 8000)
        assertTrue(size.pixels <= DECODE_MAX_PIXELS, "像素必须落回预算内，实际 ${size.pixels}")
        assertTrue(maxOf(size.width, size.height) <= DECODE_MAX_SIDE)
        assertEquals(size.width, size.height)
    }

    @Test
    fun `pixel cap keeps aspect ratio`() {
        val size = decodeTargetSize(6000, 5000)
        assertTrue(size.pixels <= DECODE_MAX_PIXELS, "实际 ${size.pixels}")
        val original = 6000f / 5000f
        val scaled = size.width.toFloat() / size.height.toFloat()
        assertTrue(kotlin.math.abs(original - scaled) < 0.01f, "等比失真：$original vs $scaled")
    }

    @Test
    fun `zero or negative size never returns zero`() {
        val zero = decodeTargetSize(0, 0)
        assertTrue(zero.width >= 1 && zero.height >= 1)
        val negative = decodeTargetSize(-5, 100)
        assertTrue(negative.width >= 1 && negative.height >= 1)
    }

    @Test
    fun `vertical tiling only triggers on tall strips and covers full height seamlessly`() {
        assertEquals(emptyList(), planVerticalTiles(3000, 4000))
        assertEquals(emptyList(), planVerticalTiles(8000, 8000))
        val slices = planVerticalTiles(800, 10000, tileHeight = 2048)
        assertEquals(5, slices.size)
        assertEquals(0, slices.first().top)
        assertEquals(10000, slices.sumOf { it.height })
        assertEquals(10000, slices.last().top + slices.last().height)
    }

    @Test
    fun `reader display budget keeps standard pages untouched and caps huge photos`() {
        val normal = readerDecodeTargetSize(1200, 1800)
        assertEquals(1200, normal.width)
        assertEquals(1800, normal.height)

        val hdManga = readerDecodeTargetSize(1600, 2400)
        assertEquals(1600, hdManga.width)
        assertEquals(2400, hdManga.height)

        // 3200×4800 超清扫描原片在 16GB+ 默认预算下必须 100% 零缩放保留
        val ultraHd = readerDecodeTargetSize(3200, 4800)
        assertEquals(3200, ultraHd.width)
        assertEquals(4800, ultraHd.height)

        val gib = 1024L * 1024L * 1024L
        assertEquals(2880 to 8_000_000L, computeAdaptiveReaderDisplayBudget(8L * gib, 4))
        assertEquals(READER_DISPLAY_MAX_SIDE to READER_DISPLAY_MAX_PIXELS, computeAdaptiveReaderDisplayBudget(16L * gib, 12))
        assertEquals(2560 to 6_400_000L, computeAdaptiveVerticalDisplayBudget(8L * gib, 4))
        assertEquals(READER_VERTICAL_MAX_SIDE to READER_VERTICAL_MAX_PIXELS, computeAdaptiveVerticalDisplayBudget(16L * gib, 12))

        val hugePhoto = readerDecodeTargetSize(6000, 4000)
        assertTrue(hugePhoto.pixels <= READER_DISPLAY_MAX_PIXELS, "实际 ${hugePhoto.pixels}")
        assertTrue(maxOf(hugePhoto.width, hugePhoto.height) <= READER_DISPLAY_MAX_SIDE)
        val origRatio = 6000f / 4000f
        val newRatio = hugePhoto.width.toFloat() / hugePhoto.height.toFloat()
        assertTrue(kotlin.math.abs(origRatio - newRatio) < 0.02f)
    }

    @Test
    fun `verticalTileScale caps ultra-tall and wide strips within width and total pixel budgets`() {
        assertEquals(1f, verticalTileScale(800, 10_000))
        assertEquals(2048, READER_TILE_MAX_WIDTH)
        assertEquals(10_000_000L, READER_TILE_MAX_TOTAL_PIXELS)

        val s1 = verticalTileScale(2048, 32_768)
        assertTrue(s1 < 1f)
        val w1 = (2048 * s1).toInt()
        val h1 = (32_768 * s1).toInt()
        assertTrue(w1 <= READER_TILE_MAX_WIDTH, "scaled width $w1 exceeds $READER_TILE_MAX_WIDTH")
        assertTrue(w1.toLong() * h1.toLong() <= READER_TILE_MAX_TOTAL_PIXELS, "pixels ${w1.toLong() * h1} exceeds budget")

        val s2 = verticalTileScale(4096, 40_000)
        assertTrue(s2 < 1f)
        val w2 = (4096 * s2).toInt()
        val h2 = (40_000 * s2).toInt()
        assertTrue(w2 <= READER_TILE_MAX_WIDTH, "scaled width $w2 exceeds $READER_TILE_MAX_WIDTH")
        assertTrue(w2.toLong() * h2.toLong() <= READER_TILE_MAX_TOTAL_PIXELS, "pixels ${w2.toLong() * h2} exceeds budget")
    }
}
