package app.gamanga.desktop.model

import kotlin.math.abs

enum class ReaderBgPreset(val label: String, val argb: Long, val isLight: Boolean) {
    EYE_CARE("护眼灰", 0xFF23272AL, isLight = false),
    OLED("纯黑", 0xFF000000L, isLight = false),
    WARM("暖纸", 0xFFF3ECD8L, isLight = true),
    WHITE("白色", 0xFFF7F7F5L, isLight = true);

    companion object {
        fun of(value: String?): ReaderBgPreset = entries.firstOrNull { it.name == value } ?: EYE_CARE
    }
}

enum class ReaderFilterPreset(val label: String) {
    NONE("原图"),
    WARM("护眼"),
    INVERT("反色");

    companion object {
        fun of(value: String?): ReaderFilterPreset = entries.firstOrNull { it.name == value } ?: NONE
    }
}

data class ReaderVisualSettings(
    val bgPreset: ReaderBgPreset = ReaderBgPreset.EYE_CARE,
    val filterPreset: ReaderFilterPreset = ReaderFilterPreset.NONE,
    val brightness: Float = 1.0f,
    val contrast: Float = 1.0f,
) {
    val isDefaultAppearance: Boolean
        get() = bgPreset == ReaderBgPreset.EYE_CARE &&
            filterPreset == ReaderFilterPreset.NONE &&
            abs(brightness - 1f) < 0.005f &&
            abs(contrast - 1f) < 0.005f

    companion object {
        const val BRIGHTNESS_MIN = 0.6f
        const val BRIGHTNESS_MAX = 1.3f
        const val CONTRAST_MIN = 0.7f
        const val CONTRAST_MAX = 1.4f
        const val STEP = 0.1f

        const val KEY_BG_PRESET = "reader.bgPreset"
        const val KEY_FILTER_PRESET = "reader.filterPreset"
        const val KEY_BRIGHTNESS = "reader.brightness"
        const val KEY_CONTRAST = "reader.contrast"
        const val KEY_AUTO_NEXT = "reader.autoNextChapter"
        const val KEY_AUTO_SCROLL_SPEED = "reader.autoScrollSpeed"
    }
}

/**
 * 构建 Compose `ColorMatrix` 所需的 4x5 矩阵（偏移量为 0..255）。
 * 全默认时返回 `null`，避免阅读器常驻挂接滤镜。
 */
internal fun buildColorMatrixValues(settings: ReaderVisualSettings): FloatArray? {
    val b = settings.brightness.coerceIn(ReaderVisualSettings.BRIGHTNESS_MIN, ReaderVisualSettings.BRIGHTNESS_MAX)
    val c = settings.contrast.coerceIn(ReaderVisualSettings.CONTRAST_MIN, ReaderVisualSettings.CONTRAST_MAX)
    if (settings.filterPreset == ReaderFilterPreset.NONE &&
        abs(b - 1f) < 0.005f &&
        abs(c - 1f) < 0.005f
    ) {
        return null
    }
    val baseScale = b * c
    val baseOffset = 128f * b * (1f - c)

    val (rGain, gGain, bGain, invert) = when (settings.filterPreset) {
        ReaderFilterPreset.NONE -> Quad(1f, 1f, 1f, false)
        // 柔和纸白护眼：只轻微降低约 5.5% 蓝光与 1.5% 绿光，配合阅读器微细纸张纹理叠加，避免明显发黄
        ReaderFilterPreset.WARM -> Quad(1f, 0.985f, 0.945f, false)
        ReaderFilterPreset.INVERT -> Quad(1f, 1f, 1f, true)
    }

    val sign = if (invert) -1f else 1f
    val extraOffset = if (invert) 255f else 0f

    val rScale = sign * baseScale * rGain
    val gScale = sign * baseScale * gGain
    val bScale = sign * baseScale * bGain
    val rOff = extraOffset + sign * baseOffset * rGain
    val gOff = extraOffset + sign * baseOffset * gGain
    val bOff = extraOffset + sign * baseOffset * bGain

    return floatArrayOf(
        rScale, 0f, 0f, 0f, rOff,
        0f, gScale, 0f, 0f, gOff,
        0f, 0f, bScale, 0f, bOff,
        0f, 0f, 0f, 1f, 0f,
    )
}

private data class Quad(val r: Float, val g: Float, val b: Float, val invert: Boolean)
