package app.gamanga.desktop.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import app.gamanga.desktop.core.AppMotionStore
import app.gamanga.desktop.core.Win32FfmInterop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 全局减弱动效信号，由 [AppTheme] 自动注入全应用所有窗口。 */
internal val LocalReduceMotion = compositionLocalOf { false }

/**
 * 应用主题：注入动态 [LocalGamangaColors] 与 [LocalReduceMotion]，并在 Windows 下同步顶层窗口 DWM 暗色边框。
 */
@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val reduced by AppMotionStore.reduced.collectAsState()
    val colors by AppThemeStore.colors.collectAsState()

    LaunchedEffect(colors.isDark) {
        withContext(Dispatchers.IO) {
            Win32FfmInterop.applyWindowsDarkModeToProcessWindows(colors.isDark)
        }
    }

    CompositionLocalProvider(
        LocalGamangaColors provides colors,
        LocalReduceMotion provides reduced,
        LocalContentColor provides colors.textPrimary,
    ) {
        MaterialTheme(
            colorScheme = colors.toMaterialColorScheme(),
            typography = AppTypography,
            content = content,
        )
    }
}

private fun GamangaColors.toMaterialColorScheme(): ColorScheme = if (isDark) {
    darkColorScheme(
        primary = accent,
        onPrimary = onAccent,
        primaryContainer = accentSoft,
        onPrimaryContainer = accentText,
        secondary = textSecondary,
        onSecondary = onAccent,
        tertiary = warning,
        onTertiary = textPrimary,
        background = bgBase,
        onBackground = textPrimary,
        surface = bgElevatedSolid,
        onSurface = textPrimary,
        surfaceVariant = bgSunken,
        onSurfaceVariant = textSecondary,
        outline = textTertiary,
        error = danger,
        onError = onAccent,
    )
} else {
    lightColorScheme(
        primary = accent,
        onPrimary = onAccent,
        primaryContainer = accentSoft,
        onPrimaryContainer = accentText,
        secondary = textSecondary,
        onSecondary = onAccent,
        tertiary = warning,
        onTertiary = textPrimary,
        background = bgBase,
        onBackground = textPrimary,
        surface = bgElevatedSolid,
        onSurface = textPrimary,
        surfaceVariant = bgSunken,
        onSurfaceVariant = textSecondary,
        outline = textTertiary,
        error = danger,
        onError = onAccent,
    )
}

/**
 * 排版：直接由 [Tokens.Type] 的「角色表」生成（UI-SPEC 4.3）。
 *
 * 字体：家族统一 [AppFont.Ui]（MiSans）。中英混排靠 [MixText] 在文本内部按字符分段
 * ——家族级回落不生效，原因见 `AppFont.kt` 文件头。
 */
private val AppTypography: Typography = Typography(
    displayLarge = Tokens.Type.Title.toTextStyle(),
    displayMedium = Tokens.Type.Title.toTextStyle(),
    displaySmall = Tokens.Type.Title.toTextStyle(),
    headlineLarge = Tokens.Type.Title.toTextStyle(),
    headlineMedium = Tokens.Type.Title.toTextStyle(),
    headlineSmall = Tokens.Type.Title.toTextStyle(),
    titleLarge = Tokens.Type.Title.toTextStyle(),
    titleMedium = Tokens.Type.Subtitle.toTextStyle(),
    titleSmall = Tokens.Type.Subtitle.toTextStyle(),
    bodyLarge = Tokens.Type.Body.toTextStyle(),
    bodyMedium = Tokens.Type.Body.toTextStyle(),
    bodySmall = Tokens.Type.Caption.toTextStyle(),
    labelLarge = Tokens.Type.Body.toTextStyle(),
    labelMedium = Tokens.Type.Caption.toTextStyle(),
    labelSmall = Tokens.Type.Micro.toTextStyle(),
)
