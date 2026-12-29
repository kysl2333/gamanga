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

/** 阅读器展示解码预算：常规及 3200×4800 超清扫描原片（≤ 4800 边且 ≤ 1600 万像素 ≈ 64MB ARGB）零缩放直出原图。 */
internal const val READER_DISPLAY_MAX_SIDE = 4800
internal const val READER_DISPLAY_MAX_PIXELS = 16_000_000L
/** 条漫展示解码预算：单页上限 40MB ARGB，多页连续驻留兼顾放大锐度与整体内存水位。 */
internal const val READER_VERTICAL_MAX_SIDE = 3200
internal const val READER_VERTICAL_MAX_PIXELS = 10_000_000L
internal const val READER_TILE_MAX_WIDTH = 2048
/** 超长条漫分片后的单页总像素上限（1000 万 ≈ 40MB ARGB），防止多张长图同时驻留导致内存飙升。 */
internal const val READER_TILE_MAX_TOTAL_PIXELS = 10_000_000L

/** 按本机物理内存与核心数自适应选择阅读器展示解码上限，16GB+ 保留完整 16MP 原片，低配机守住内存红线。 */
internal fun computeAdaptiveReaderDisplayBudget(
    totalSystemRamBytes: Long,
    cpuCores: Int,
): Pair<Int, Long> {
    val gib = 1024L * 1024L * 1024L
    return if ((totalSystemRamBytes in 1L..(9L * gib)) || cpuCores <= 4) {
        2880 to 8_000_000L
    } else {
        READER_DISPLAY_MAX_SIDE to READER_DISPLAY_MAX_PIXELS
    }
}

/** 按本机物理内存与核心数自适应选择条漫展示解码上限。 */
internal fun computeAdaptiveVerticalDisplayBudget(
    totalSystemRamBytes: Long,
    cpuCores: Int,
): Pair<Int, Long> {
    val gib = 1024L * 1024L * 1024L
    return if ((totalSystemRamBytes in 1L..(9L * gib)) || cpuCores <= 4) {
        2560 to 6_400_000L
    } else {
        READER_VERTICAL_MAX_SIDE to READER_VERTICAL_MAX_PIXELS
    }
}

internal const val TILE_HEIGHT_PX = 2048

/** 计算超长条漫分片路径的统一等比缩放因子（同时受最大宽与单页总像素预算约束）。 */
internal fun verticalTileScale(
    width: Int,
    height: Int,
    maxWidth: Int = READER_TILE_MAX_WIDTH,
    maxTotalPixels: Long = READER_TILE_MAX_TOTAL_PIXELS,
): Float {
    if (width <= 0 || height <= 0) return 1f
    val widthScale = if (width > maxWidth) maxWidth.toFloat() / width else 1f
    val rawPixels = width.toLong() * height.toLong()
    val pixelScale = if (rawPixels > maxTotalPixels) {
        sqrt(maxTotalPixels.toDouble() / rawPixels.toDouble()).toFloat()
    } else 1f
    return minOf(widthScale, pixelScale).coerceAtMost(1f)
}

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
