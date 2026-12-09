package app.gamanga.desktop.model

import kotlin.math.sqrt

/**
 * 图片解码的内存预算。
 *
 * 只对超出极限尺寸的页面等比限制，正常页面保持原像素尺寸；超长条漫通过纵向分片保留清晰度。
 */
internal const val DECODE_MAX_SIDE = 6144

/** 解码后的最大总像素（宽 × 高）。2400 万 ≈ 96MB（ARGB）。 */
internal const val DECODE_MAX_PIXELS = 24_000_000L

/** 阅读器展示解码预算：常规漫画页面（≤ 2560 边且 ≤ 640 万像素）零缩放，高分大图收敛至约 25MB ARGB。 */
internal const val READER_DISPLAY_MAX_SIDE = 2560
internal const val READER_DISPLAY_MAX_PIXELS = 6_400_000L
internal const val READER_TILE_MAX_WIDTH = 2048

internal const val TILE_HEIGHT_PX = 2048

/** 解码目标尺寸。 */
internal data class DecodeSize(val width: Int, val height: Int) {
    val pixels: Long get() = width.toLong() * height
}

internal data class VerticalTileSlice(val top: Int, val height: Int)

internal fun readerDecodeTargetSize(width: Int, height: Int): DecodeSize =
    decodeTargetSize(
        width = width,
        height = height,
        maxSide = READER_DISPLAY_MAX_SIDE,
        maxPixels = READER_DISPLAY_MAX_PIXELS,
    )

internal fun decodeTargetSize(
    width: Int,
    height: Int,
    maxSide: Int = DECODE_MAX_SIDE,
    maxPixels: Long = DECODE_MAX_PIXELS,
): DecodeSize {
    if (width <= 0 || height <= 0) return DecodeSize(maxOf(1, width), maxOf(1, height))
    val longSide = maxOf(width, height)
    val sideScale = if (longSide > maxSide) maxSide.toFloat() / longSide else 1f
    val pixels = width.toLong() * height.toLong()
    val pixelScale = if (pixels > maxPixels) {
        sqrt(maxPixels.toDouble() / pixels.toDouble()).toFloat()
    } else 1f
    val scale = minOf(sideScale, pixelScale)
    if (scale >= 1f) return DecodeSize(width, height)
    return DecodeSize(
        width = maxOf(1, (width * scale).toInt()),
        height = maxOf(1, (height * scale).toInt()),
    )
}

internal fun shouldTileVertically(
    width: Int,
    height: Int,
    maxSide: Int = DECODE_MAX_SIDE,
): Boolean = width > 0 && height > maxSide && height.toLong() >= width.toLong() * 3L

internal fun planVerticalTiles(
    width: Int,
    height: Int,
    tileHeight: Int = TILE_HEIGHT_PX,
    maxSide: Int = DECODE_MAX_SIDE,
): List<VerticalTileSlice> {
    if (!shouldTileVertically(width, height, maxSide)) return emptyList()
    val step = tileHeight.coerceAtLeast(256)
    val slices = mutableListOf<VerticalTileSlice>()
    var top = 0
    while (top < height) {
        val h = minOf(step, height - top)
        slices += VerticalTileSlice(top = top, height = h)
        top += h
    }
    return slices
}
