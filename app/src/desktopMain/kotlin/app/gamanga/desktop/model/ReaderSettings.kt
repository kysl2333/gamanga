package app.gamanga.desktop.model

import kotlin.math.pow

/** 阅读方式。 */
enum class ReaderMode(val label: String) {
    /**
     * 竖向连续滚动（默认，适合条漫与常规页漫）。
     * CONSTRAINT: 内部枚举名保持 VERTICAL 不变以兼容既有偏好持久化值。
     */
    VERTICAL("条漫"),

    /** 单页：一次一页，铺满可视区。 */
    SINGLE("单页"),

    /** 双页：一次两页并排（实体书观感）。 */
    DOUBLE("双页");

    companion object {
        fun of(value: String?): ReaderMode = entries.firstOrNull { it.name == value } ?: VERTICAL
    }
}

/** 翻页方向。只影响单页/双页；竖向连续不区分方向。 */
enum class ReaderDirection(val label: String) {
    LTR("左→右"),
    RTL("右→左");

    companion object {
        fun of(value: String?): ReaderDirection = entries.firstOrNull { it.name == value } ?: LTR
    }
}

/** AI 分镜阅读顺序（独立于翻译与超分，可覆盖阅读器翻页方向）。 */
enum class GuidedDirectionMode(val label: String, val shortLabel: String) {
    FOLLOW_READER("跟随阅读器", "跟随"),
    RTL("日漫 右→左", "右→左"),
    LTR("美漫 左→右", "左→右");

    companion object {
        fun of(value: String?): GuidedDirectionMode =
            entries.firstOrNull { it.name == value } ?: FOLLOW_READER
    }
}

/** 分镜开启时的鼠标滚轮行为，独立于阅读器默认翻页设置。 */
enum class GuidedWheelMode(val label: String) {
    STEP_PANEL("切分镜"),
    FLIP_PAGE("直接翻页");

    companion object {
        fun of(value: String?): GuidedWheelMode =
            entries.firstOrNull { it.name == value } ?: STEP_PANEL
    }
}

/** 阅读器鼠标右键按住手势行为。 */
enum class ReaderRightClickAction(val label: String) {
    MAGNIFIER("放大镜"),
    DRAG_ZOOM("按住缩放"),
    OFF("关闭");

    companion object {
        fun of(value: String?): ReaderRightClickAction =
            entries.firstOrNull { it.name == value } ?: MAGNIFIER
    }
}

/** 渲染期网点抗摩尔纹模式。 */
enum class AntiMoireMode(val label: String, val prefValue: String) {
    OFF("关闭", "0"),
    AUTO("开启", "1"),
    FORCE("强制", "2");

    val isEnabled: Boolean get() = this != OFF
    val forceWithUpscale: Boolean get() = this == FORCE

    companion object {
        fun of(value: String?): AntiMoireMode = when (value) {
            "0", "OFF" -> OFF
            "2", "FORCE" -> FORCE
            else -> AUTO
        }
    }
}

/**
 * 阅读器显示设置。
 *
 * [zoom] 是「适应高度」基准宽度的倍率：1.0 = 页面按视口高度完整显示（默认
 * 显示方式）。竖向连续模式下表现为列宽；单页/双页模式下经布局尺寸直接
 * 缩放图片本体。0.4×~6.0× 两种模式通用。
 */
data class ReaderSettings(
    val mode: ReaderMode = ReaderMode.VERTICAL,
    val zoom: Float = 1.0f,
    val direction: ReaderDirection = ReaderDirection.LTR,
    val coverOffset: Boolean = false,
    val doublePageGapDp: Int = DEFAULT_DOUBLE_PAGE_GAP_DP,
    val antiMoireMode: AntiMoireMode = AntiMoireMode.AUTO,
    val guidedView: Boolean = false,
) {
    val antiMoire: Boolean get() = antiMoireMode.isEnabled

    fun zoomIn() = copy(zoom = scaleZoom(zoom, +1f))
    fun zoomOut() = copy(zoom = scaleZoom(zoom, -1f))

    companion object {
        const val ZOOM_MIN = 0.4f
        const val ZOOM_MAX = 6.0f
        const val ZOOM_STEP = 0.14f
        // CONSTRAINT: 缩放采用乘法等比步进（每档 28%），确保从 0.4x 到 6.0x 全程视觉缩放速率恒定，
        // 避免线性加法在高倍率（填满屏幕后）出现“越放大越慢”的粘滞感。
        const val ZOOM_FACTOR_PER_STEP = 1.28f

        fun scaleZoom(currentZoom: Float, steps: Float): Float {
            if (!currentZoom.isFinite() || currentZoom <= 0f) return 1.0f
            if (!steps.isFinite() || steps == 0f) return currentZoom.coerceIn(ZOOM_MIN, ZOOM_MAX)
            val scaled = currentZoom * ZOOM_FACTOR_PER_STEP.toDouble().pow(steps.toDouble()).toFloat()
            return scaled.coerceIn(ZOOM_MIN, ZOOM_MAX)
        }

        const val DEFAULT_DOUBLE_PAGE_GAP_DP = 0
        const val DOUBLE_PAGE_GAP_MIN_DP = 0
        const val DOUBLE_PAGE_GAP_MAX_DP = 50

        // prefs 的 key 都带 reader. 前缀，避免和别的设置撞
        const val KEY_MODE = "reader.mode"
        const val KEY_ZOOM = "reader.zoom"
        const val KEY_DIRECTION = "reader.direction"
        const val KEY_COVER_OFFSET = "reader.coverOffset"
        const val KEY_DOUBLE_PAGE_GAP = "reader.doublePageGap"
        const val KEY_MANGA_DOUBLE_PAGE_GAP_PREFIX = "reader.mangaDoublePageGap."
        const val KEY_ANTI_MOIRE = "reader.antiMoire"
        const val KEY_MANGA_ANTI_MOIRE_PREFIX = "reader.mangaAntiMoire."
        const val KEY_GUIDED_VIEW = "reader.guidedView"
        const val KEY_MANGA_GUIDED_VIEW_PREFIX = "reader.mangaGuidedView."
        const val KEY_GUIDED_DIRECTION = "reader.guidedDirection"
        const val KEY_GUIDED_WHEEL_MODE = "reader.guidedWheelMode"
        const val KEY_GUIDED_DIM_MASK = "reader.guidedDimMask"
        const val KEY_GUIDED_FULL_PAGE_FIRST = "reader.guidedFullPageFirst"
        const val KEY_RIGHT_CLICK_ACTION = "reader.rightClickAction"

        fun normalizeDoublePageGap(dp: Int): Int =
            dp.coerceIn(DOUBLE_PAGE_GAP_MIN_DP, DOUBLE_PAGE_GAP_MAX_DP)
    }
}
