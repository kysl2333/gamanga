package app.gamanga.desktop.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import app.gamanga.desktop.core.Win32FfmInterop
import app.gamanga.desktop.data.LibraryRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 应用外观模式：跟随系统、亮色、标准深色。 */
enum class AppThemeMode(val key: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "亮色"),
    DARK("dark", "深色");

    companion object {
        fun fromKey(raw: String?): AppThemeMode =
            entries.firstOrNull { it.key == raw } ?: SYSTEM
    }
}

/** 亮色专属主题色板（深色模式独立采用标准深色，不套用亮色强调色）。 */
enum class AppAccentPalette(
    val key: String,
    val label: String,
    val previewColor: Color,
) {
    SKY_BLUE("blue", "晴空蓝", Color(0xFF0A84FF)),
    SAKURA_PINK("pink", "樱花粉", Color(0xFFFB7299)),
    MINT_GREEN("mint", "薄荷绿", Color(0xFF0BC8A2)),
    PURE_WHITE("white", "纯白", Color(0xFF373744));

    companion object {
        fun fromKey(raw: String?): AppAccentPalette =
            entries.firstOrNull { it.key == raw } ?: SKY_BLUE
    }
}

/**
 * 全应用动态颜色语义表（亮色四主题 + 标准深色共享契约）。
 *
 * CONSTRAINT: 成功绿 / 警告琥珀 / 危险红三色受三色边界保护，不随主题色变更。
 */
@Immutable
data class GamangaColors(
    val isDark: Boolean,
    val bgBase: Color,
    val bgElevated: Color,
    val bgElevatedSolid: Color,
    val bgSunken: Color,
    val hoverNeutral: Color,
    val hoverCollapsible: Color,
    val borderHairline: Color,
    val borderHighlight: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val accent: Color,
    val accentHover: Color,
    val accentSoft: Color,
    val accentText: Color,
    val onAccent: Color,
    val indicator: Color,
    val switchThumbOn: Color,
    val switchTrackOff: Color,
    val switchThumbOff: Color,
    val success: Color,
    val warning: Color,
    val danger: Color,
    val dangerHover: Color,
    val dangerSoft: Color,
    val readerSurface: Color,
    val readerSurfaceBorder: Color,
    val readerSurfaceHover: Color,
    val readerInk: Color,
    val readerInkSecondary: Color,
    val readerInkTertiary: Color,
    val readerInkAccent: Color,
    val imagePlaceholder: Color,
    val coverFallbackTint: Color,
)

/** 五套已定稿颜色方案（4 套亮色 + 1 套标准深色）。 */
object GamangaPalettes {

    private val LightSurfaceBase = GamangaColors(
        isDark = false,
        bgBase = Color(0xFFF6F6F8),
        bgElevated = Color(0xB8FFFFFF),
        bgElevatedSolid = Color(0xFFFFFFFF),
        bgSunken = Color(0xFFF9F9FB),
        hoverNeutral = Color(0xFFF9F9FB),
        hoverCollapsible = Color(0xFFF9F9FB),
        borderHairline = Color(0x0F000000),
        borderHighlight = Color(0xA6FFFFFF),
        textPrimary = Color(0xFF1C1C1E),
        textSecondary = Color(0xFF6E6E73),
        textTertiary = Color(0xFFA1A1A6),
        accent = Color(0xFF0A84FF),
        accentHover = Color(0xFF0073E6),
        accentSoft = Color(0x1A0A84FF),
        accentText = Color(0xFF0070E0),
        onAccent = Color(0xFFFFFFFF),
        indicator = Color(0xFF0A84FF),
        switchThumbOn = Color(0xFFFFFFFF),
        switchTrackOff = Color(0xFFD6D6DC),
        switchThumbOff = Color(0xFFFFFFFF),
        success = Color(0xFF30B15A),
        warning = Color(0xFFE8A33D),
        danger = Color(0xFFFF453A),
        dangerHover = Color(0xFFE03930),
        dangerSoft = Color(0x1AFF453A),
        readerSurface = Color(0xFFFFFFFF),
        readerSurfaceBorder = Color(0x14000000),
        readerSurfaceHover = Color(0x0F000000),
        readerInk = Color(0xFF1C1C1E),
        readerInkSecondary = Color(0xFF6E6E73),
        readerInkTertiary = Color(0xFFA1A1A6),
        readerInkAccent = Color(0xFF0A84FF),
        imagePlaceholder = Color(0xFFF9F9FB),
        coverFallbackTint = Color(0xFF7C6BD6),
    )

    /** 亮色 · 晴空蓝（默认）。 */
    val SkyBlueLight: GamangaColors = LightSurfaceBase

    /** 亮色 · 樱花粉。 */
    val SakuraPinkLight: GamangaColors = LightSurfaceBase.copy(
        accent = Color(0xFFFB7299),
        accentHover = Color(0xFFEA5D86),
        accentSoft = Color(0x1FFB7299),
        accentText = Color(0xFFF7477F),
        onAccent = Color(0xFFFFFFFF),
        indicator = Color(0xFFFB7299),
        readerInkAccent = Color(0xFFFB7299),
    )

    /** 亮色 · 薄荷绿（按钮前景使用深墨绿以保障可读性，开关圆球保持纯白）。 */
    val MintGreenLight: GamangaColors = LightSurfaceBase.copy(
        accent = Color(0xFF0BC8A2),
        accentHover = Color(0xFF0AB492),
        accentSoft = Color(0x1F0BC8A2),
        accentText = Color(0xFF078168),
        onAccent = Color(0xFF07382D),
        indicator = Color(0xFF0BC8A2),
        readerInkAccent = Color(0xFF0BC8A2),
    )

    /** 亮色 · 纯白（极简黑白灰，画布以纯白为主）。 */
    val PureWhiteLight: GamangaColors = LightSurfaceBase.copy(
        bgBase = Color(0xFFFFFFFF),
        bgElevated = Color(0xEBFFFFFF),
        bgElevatedSolid = Color(0xFFFFFFFF),
        bgSunken = Color(0xFFF4F4F5),
        hoverNeutral = Color(0xFFF4F4F5),
        hoverCollapsible = Color(0xFFF4F4F5),
        borderHairline = Color(0x14000000),
        textPrimary = Color(0xFF1C1C1E),
        textSecondary = Color(0xFF6E6E73),
        textTertiary = Color(0xFF8E8E93),
        accent = Color(0xFF373744),
        accentHover = Color(0xFF373839),
        accentSoft = Color(0x0F000000),
        accentText = Color(0xFF1C1C1E),
        onAccent = Color(0xFFFFFFFF),
        indicator = Color(0xFF373744),
        readerSurface = Color(0xFFFFFFFF),
        readerSurfaceBorder = Color(0x17000000),
        readerInkAccent = Color(0xFF373744),
        imagePlaceholder = Color(0xFFF4F4F5),
    )

    /** 标准深色（冷暗灰层次 + 石墨灰强调 + 高反差亮灰指示色）。 */
    val DarkStandard: GamangaColors = GamangaColors(
        isDark = true,
        bgBase = Color(0xFF121214),
        bgElevated = Color(0xD91C1C1F),
        bgElevatedSolid = Color(0xFF1C1C1F),
        bgSunken = Color(0xFF242428),
        hoverNeutral = Color(0xFF2C2C31),
        hoverCollapsible = Color(0xFF2C2C31),
        borderHairline = Color(0x14FFFFFF),
        borderHighlight = Color(0x1FFFFFFF),
        textPrimary = Color(0xFFF2F2F7),
        textSecondary = Color(0xFF98989F),
        textTertiary = Color(0xFF7A7A82),
        accent = Color(0xFF373839),
        accentHover = Color(0xFF48494B),
        accentSoft = Color(0x14FFFFFF),
        accentText = Color(0xFFEBEBEB),
        onAccent = Color(0xFFFFFFFF),
        indicator = Color(0xFFEBEBEB),
        switchThumbOn = Color(0xFF1C1C1F),
        switchTrackOff = Color(0xFF3A3A3F),
        switchThumbOff = Color(0xFF8E8E93),
        success = Color(0xFF30B15A),
        warning = Color(0xFFE8A33D),
        danger = Color(0xFFFF453A),
        dangerHover = Color(0xFFE03930),
        dangerSoft = Color(0x24FF453A),
        readerSurface = Color(0xFF1E1E22),
        readerSurfaceBorder = Color(0x1FFFFFFF),
        readerSurfaceHover = Color(0xFF2C2C31),
        readerInk = Color(0xFFF2F2F7),
        readerInkSecondary = Color(0xFF98989F),
        readerInkTertiary = Color(0xFF7A7A82),
        readerInkAccent = Color(0xFFEBEBEB),
        imagePlaceholder = Color(0xFF242428),
        coverFallbackTint = Color(0xFF8E7EE8),
    )

    fun resolve(mode: AppThemeMode, palette: AppAccentPalette, systemIsDark: Boolean): GamangaColors {
        val useDark = when (mode) {
            AppThemeMode.SYSTEM -> systemIsDark
            AppThemeMode.LIGHT -> false
            AppThemeMode.DARK -> true
        }
        if (useDark) return DarkStandard
        return when (palette) {
            AppAccentPalette.SKY_BLUE -> SkyBlueLight
            AppAccentPalette.SAKURA_PINK -> SakuraPinkLight
            AppAccentPalette.MINT_GREEN -> MintGreenLight
            AppAccentPalette.PURE_WHITE -> PureWhiteLight
        }
    }
}

/** 全局主题色 CompositionLocal（由 [AppTheme] 自动注入全部应用窗口）。 */
internal val LocalGamangaColors = staticCompositionLocalOf { GamangaPalettes.SkyBlueLight }

/** 全局主题状态管理：持久化模式/色板选择，实时响应 Windows 深浅色切换。 */
object AppThemeStore {
    const val PREF_THEME_MODE = "ui.themeMode"
    const val PREF_ACCENT_PALETTE = "ui.accentPalette"

    private val _mode = MutableStateFlow(AppThemeMode.SYSTEM)
    val mode: StateFlow<AppThemeMode> = _mode.asStateFlow()

    private val _palette = MutableStateFlow(AppAccentPalette.SKY_BLUE)
    val palette: StateFlow<AppAccentPalette> = _palette.asStateFlow()

    private val _systemIsDark = MutableStateFlow(false)
    val systemIsDark: StateFlow<Boolean> = _systemIsDark.asStateFlow()

    private val _colors = MutableStateFlow(GamangaPalettes.SkyBlueLight)
    val colors: StateFlow<GamangaColors> = _colors.asStateFlow()

    fun currentColors(): GamangaColors = _colors.value

    fun loadFrom(repository: LibraryRepository) {
        val nextMode = AppThemeMode.fromKey(repository.getPref(PREF_THEME_MODE))
        val nextPalette = AppAccentPalette.fromKey(repository.getPref(PREF_ACCENT_PALETTE))
        val sysDark = !Win32FfmInterop.isWindowsAppsUseLightTheme()
        synchronized(this) {
            _mode.value = nextMode
            _palette.value = nextPalette
            _systemIsDark.value = sysDark
            recomputeLocked()
        }
    }

    fun setMode(mode: AppThemeMode, repository: LibraryRepository? = null) {
        synchronized(this) {
            _mode.value = mode
            recomputeLocked()
        }
        repository?.setPref(PREF_THEME_MODE, mode.key)
    }

    fun setPalette(palette: AppAccentPalette, repository: LibraryRepository? = null) {
        synchronized(this) {
            _palette.value = palette
            recomputeLocked()
        }
        repository?.setPref(PREF_ACCENT_PALETTE, palette.key)
    }

    fun updateSystemDark(isDark: Boolean) {
        synchronized(this) {
            if (_systemIsDark.value == isDark) return
            _systemIsDark.value = isDark
            recomputeLocked()
        }
    }

    fun startSystemWatcher() {
        Win32FfmInterop.startWindowsThemeWatcher { lightTheme ->
            updateSystemDark(!lightTheme)
        }
    }

    private fun recomputeLocked() {
        _colors.value = GamangaPalettes.resolve(
            mode = _mode.value,
            palette = _palette.value,
            systemIsDark = _systemIsDark.value,
        )
    }
}
