package app.gamanga.desktop.model

/**
 * 切白边模式（仅支持关闭与手动四向裁切）。
 */
enum class CropMode(val label: String) {
    OFF("关闭"),
    MANUAL("手动");

    companion object {
        fun of(value: String?): CropMode = entries.firstOrNull { it.name == value } ?: OFF
    }
}

/**
 * 阅读器画面旋转角度（单本独立记忆，兼容单页 / 双页 / 条漫与手动切白边）。
 */
enum class ReaderRotation(val degrees: Int, val label: String) {
    DEG_0(0, "0°"),
    DEG_90(90, "90°"),
    DEG_180(180, "180°"),
    DEG_270(270, "270°");

    val isQuarterTurn: Boolean get() = degrees == 90 || degrees == 270

    fun rotateClockwise(): ReaderRotation = when (this) {
        DEG_0 -> DEG_90
        DEG_90 -> DEG_180
        DEG_180 -> DEG_270
        DEG_270 -> DEG_0
    }

    fun rotateCounterClockwise(): ReaderRotation = when (this) {
        DEG_0 -> DEG_270
        DEG_90 -> DEG_0
        DEG_180 -> DEG_90
        DEG_270 -> DEG_180
    }

    companion object {
        const val KEY_MANGA_ROTATION_PREFIX = "reader.rotation.manga."

        fun ofDegrees(deg: Int): ReaderRotation {
            val normalized = ((deg % 360) + 360) % 360
            return entries.firstOrNull { it.degrees == normalized } ?: DEG_0
        }

        fun of(raw: String?): ReaderRotation {
            if (raw.isNullOrBlank()) return DEG_0
            raw.toIntOrNull()?.let { return ofDegrees(it) }
            return entries.firstOrNull { it.name == raw } ?: DEG_0
        }
    }
}

/**
 * 归一化裁切区域（0f..1f），表示保留的画面矩形 [left, right] × [top, bottom]。
 */
data class CropRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0.05f)
    val height: Float get() = (bottom - top).coerceAtLeast(0.05f)
    val isIdentity: Boolean
        get() = left <= 0.001f && top <= 0.001f && right >= 0.999f && bottom >= 0.999f

    companion object {
        val FULL = CropRect(0f, 0f, 1f, 1f)
    }
}

/**
 * 阅读器切白边设置（支持全局默认与单本覆盖）。
 *
 * 支持上下左右四向独立裁切（单边 0..20%），并提供「上下联动锁」与「左右联动锁」：
 * - [lockVertical] 为 true 时，上下边同步联动（以 [manualTopPercent] 为准）；
 * - [lockHorizontal] 为 true 时，左右边同步联动（以 [manualLeftPercent] 为准）。
 */
data class ReaderCropSettings(
    val mode: CropMode = CropMode.OFF,
    val manualTopPercent: Int = 0,
    val manualBottomPercent: Int = 0,
    val manualLeftPercent: Int = 0,
    val manualRightPercent: Int = 0,
    val lockVertical: Boolean = true,
    val lockHorizontal: Boolean = true,
) {
    fun normalized(): ReaderCropSettings {
        val t = manualTopPercent.coerceIn(MANUAL_MIN, MANUAL_MAX)
        val b = if (lockVertical) t else manualBottomPercent.coerceIn(MANUAL_MIN, MANUAL_MAX)
        val l = manualLeftPercent.coerceIn(MANUAL_MIN, MANUAL_MAX)
        val r = if (lockHorizontal) l else manualRightPercent.coerceIn(MANUAL_MIN, MANUAL_MAX)
        return copy(
            manualTopPercent = t,
            manualBottomPercent = b,
            manualLeftPercent = l,
            manualRightPercent = r,
        )
    }

    fun manualCropRect(): CropRect? {
        val n = normalized()
        if (n.manualTopPercent <= 0 &&
            n.manualBottomPercent <= 0 &&
            n.manualLeftPercent <= 0 &&
            n.manualRightPercent <= 0
        ) return null
        val top = n.manualTopPercent / 100f
        val bottom = (1f - n.manualBottomPercent / 100f).coerceAtLeast(top + 0.2f)
        val left = n.manualLeftPercent / 100f
        val right = (1f - n.manualRightPercent / 100f).coerceAtLeast(left + 0.2f)
        return CropRect(
            left = left,
            top = top,
            right = right,
            bottom = bottom,
        )
    }

    companion object {
        const val MANUAL_MIN = 0
        const val MANUAL_MAX = 20
        const val MANUAL_STEP = 1

        const val KEY_CROP_MODE = "reader.cropMode"
        const val KEY_CROP_MANUAL_H = "reader.cropManualH"
        const val KEY_CROP_MANUAL_V = "reader.cropManualV"
        const val KEY_CROP_LOCK_SIDES = "reader.cropLockSides"
        const val KEY_CROP_MANUAL_TOP = "reader.cropManualTop"
        const val KEY_CROP_MANUAL_BOTTOM = "reader.cropManualBottom"
        const val KEY_CROP_MANUAL_LEFT = "reader.cropManualLeft"
        const val KEY_CROP_MANUAL_RIGHT = "reader.cropManualRight"
        const val KEY_CROP_LOCK_V = "reader.cropLockV"
        const val KEY_CROP_LOCK_H = "reader.cropLockH"
        const val KEY_AUTO_WEBTOON = "reader.autoWebtoon"
        const val KEY_MANGA_CROP_PREFIX = "reader.crop.manga."
        const val KEY_AUTO_WEBTOON_DISMISSED_PREFIX = "reader.autoWebtoon.dismissed."
    }
}

/**
 * 根据手动切白边设置得出最终绘制裁切框。
 */
internal fun resolveEffectiveCrop(
    settings: ReaderCropSettings,
): CropRect? {
    if (settings.mode != CropMode.MANUAL) return null
    val raw = settings.manualCropRect() ?: return null
    return raw.takeUnless { it.isIdentity }
}

/**
 * 条漫自动识别纯函数。
 *
 * [ratios] 为已知页面的宽高比（width / height）。
 * - 常规日漫单页约 0.65..0.78，跨页约 1.35..1.55。
 * - 长图条漫：H/W >= 2.2（ratio <= 0.455），极长切片 H/W >= 3.0（ratio <= 0.333）。
 * - 横切切片条漫（如 PDF/打包条漫每话 40~250 页等宽切片，如 640×500 ratio=1.28 与余数窄条 ratio>=2.2）：
 *   总页数 >= 40 且采样页中 >= 70% 为横向/方形切片（ratio >= 0.95），且中位宽高比落在 0.95..1.34
 *   或存在极窄横切余数条（ratio >= 2.2），与常规双开跨页本（~1.42）区分开。
 */
internal fun detectWebtoonChapter(
    ratios: Collection<Float>,
    totalPages: Int,
): Boolean {
    val valid = ratios.filter { it.isFinite() && it > 0.01f }
    if (valid.isEmpty()) return false

    val sorted = valid.sorted()
    val median = sorted[sorted.size / 2]

    // 1) 长条竖图规则：出现典型极长条漫切片（H/W >= 2.94）且整体偏竖长，直接判定
    val hasExtremeStrip = valid.any { it <= 0.34f }
    if (hasExtremeStrip && median <= 0.52f) return true

    val minSamples = minOf(3, totalPages.coerceAtLeast(1))
    if (valid.size < minSamples) return false

    val tallCount = valid.count { it <= 0.46f }
    if (tallCount * 5 >= valid.size * 3) return true // >= 60%

    // 2) 横切切片条漫规则（PDF/分片条漫常见 40~250 页、等宽 640×500 等矮切片）
    if (totalPages >= 40 && valid.size >= 4) {
        val wideOrSquareCount = valid.count { it >= 0.95f }
        if (wideOrSquareCount * 10 >= valid.size * 7) { // >= 70%
            val hasThinHorizontalSlice = valid.any { it >= 2.2f }
            val medianInSlicedBand = median in 0.95f..1.34f
            if (medianInSlicedBand || hasThinHorizontalSlice) return true
        }
    }

    return false
}

/**
 * 书库浏览器自动轻量增量扫描冷却判断（纯函数，便于单测）。
 */
internal fun shouldTriggerAutoLibraryScan(
    lastScanAtMs: Long,
    nowMs: Long,
    cooldownMs: Long = 45_000L,
    isScanning: Boolean = false,
): Boolean {
    if (isScanning) return false
    if (lastScanAtMs <= 0L) return true
    return (nowMs - lastScanAtMs) >= cooldownMs
}
