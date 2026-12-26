package app.gamanga.desktop.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.backup.SettingsConfigCodec
import app.gamanga.desktop.data.backup.SettingsSectionDefaults
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.max
import kotlin.math.min
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppThemeStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `palettes match finalized specification and lock semantic status colors`() {
        val sky = GamangaPalettes.SkyBlueLight
        assertFalse(sky.isDark)
        assertEquals(Color(0xFF0A84FF), sky.accent)
        assertEquals(Color(0xFFFFFFFF), sky.onAccent)
        assertEquals(Color(0xFF0070E0), sky.accentText)
        assertEquals(Color(0xFF0073E6), sky.accentHover)
        assertEquals(Color(0x1A0A84FF), sky.accentSoft)
        assertEquals(Color(0xFFF6F6F8), sky.bgBase)
        assertEquals(Color(0xFFFFFFFF), sky.bgElevatedSolid)
        assertEquals(Color(0xFFF9F9FB), sky.bgSunken)

        val pink = GamangaPalettes.SakuraPinkLight
        assertFalse(pink.isDark)
        assertEquals(Color(0xFFFB7299), pink.accent)
        assertEquals(Color(0xFFFFFFFF), pink.onAccent)
        assertEquals(Color(0xFFF7477F), pink.accentText)
        assertEquals(Color(0xFFEA5D86), pink.accentHover)
        assertEquals(Color(0x1FFB7299), pink.accentSoft)
        assertEquals(Color(0xFFF6F6F8), pink.bgBase)

        val mint = GamangaPalettes.MintGreenLight
        assertFalse(mint.isDark)
        assertEquals(Color(0xFF0BC8A2), mint.accent)
        assertEquals(Color(0xFF07382D), mint.onAccent)
        assertEquals(Color(0xFF078168), mint.accentText)
        assertEquals(Color(0xFF0AB492), mint.accentHover)
        assertEquals(Color(0x1F0BC8A2), mint.accentSoft)
        assertEquals(Color(0xFFFFFFFF), mint.switchThumbOn)

        val white = GamangaPalettes.PureWhiteLight
        assertFalse(white.isDark)
        assertEquals(Color(0xFF373744), white.accent)
        assertEquals(Color(0xFFFFFFFF), white.onAccent)
        assertEquals(Color(0xFF1C1C1E), white.accentText)
        assertEquals(Color(0xFF373839), white.accentHover)
        assertEquals(Color(0x0F000000), white.accentSoft)
        assertEquals(Color(0xFFFFFFFF), white.bgBase)
        assertEquals(Color(0xFFF4F4F5), white.bgSunken)
        assertEquals(Color(0x14000000), white.borderHairline)
        assertEquals(Color(0xFF8E8E93), white.textTertiary)
        assertEquals(Color(0x17000000), white.readerSurfaceBorder)

        val dark = GamangaPalettes.DarkStandard
        assertTrue(dark.isDark)
        assertEquals(Color(0xFF121214), dark.bgBase)
        assertEquals(Color(0xFF1C1C1F), dark.bgElevatedSolid)
        assertEquals(Color(0xFF242428), dark.bgSunken)
        assertEquals(Color(0xFF2C2C31), dark.hoverNeutral)
        assertEquals(Color(0xFF373839), dark.accent)
        assertEquals(Color(0xFFFFFFFF), dark.onAccent)
        assertEquals(Color(0xFFEBEBEB), dark.accentText)
        assertEquals(Color(0xFF48494B), dark.accentHover)
        assertEquals(Color(0x14FFFFFF), dark.accentSoft)
        assertEquals(Color(0xFFEBEBEB), dark.indicator)
        assertEquals(Color(0xFF1C1C1F), dark.switchThumbOn)
        assertEquals(Color(0xFF1E1E22), dark.readerSurface)
        assertEquals(Color(0x1FFFFFFF), dark.readerSurfaceBorder)

        listOf(sky, pink, mint, white, dark).forEach { colors ->
            assertEquals(Color(0xFF30B15A), colors.success)
            assertEquals(Color(0xFFE8A33D), colors.warning)
            assertEquals(Color(0xFFFF453A), colors.danger)
            assertEquals(Color(0xFFE03930), colors.dangerHover)
        }
    }

    @Test
    fun `critical theme pairs satisfy wcag aa contrast`() {
        val mint = GamangaPalettes.MintGreenLight
        assertTrue(contrastRatio(mint.onAccent, mint.accent) >= 4.5f)
        assertTrue(contrastRatio(mint.accentText, mint.bgElevatedSolid) >= 4.5f)

        val white = GamangaPalettes.PureWhiteLight
        assertTrue(contrastRatio(white.onAccent, white.accent) >= 4.5f)
        assertTrue(contrastRatio(white.accentText, white.bgBase) >= 4.5f)

        val dark = GamangaPalettes.DarkStandard
        assertTrue(contrastRatio(dark.indicator, dark.bgElevatedSolid) >= 4.5f)
        assertTrue(contrastRatio(dark.onAccent, dark.accentHover) >= 4.5f)
        assertTrue(contrastRatio(dark.accentText, dark.bgElevatedSolid) >= 4.5f)
    }

    @Test
    fun `theme store switches modes palettes and follows system state`() {
        val db = GamangaDatabaseFactory.create(temp.newFile("theme-store.db").toPath())
        val repo = LibraryRepository(db)
        try {
            AppThemeStore.setMode(AppThemeMode.SYSTEM, repo)
            AppThemeStore.setPalette(AppAccentPalette.SKY_BLUE, repo)
            AppThemeStore.updateSystemDark(false)
            assertEquals(GamangaPalettes.SkyBlueLight, AppThemeStore.currentColors())

            // 系统切为暗色且处于跟随系统模式时，立即切换至标准深色
            AppThemeStore.updateSystemDark(true)
            assertEquals(GamangaPalettes.DarkStandard, AppThemeStore.currentColors())

            // 深色期间预选樱花粉，不立即覆盖深色；切回亮色时立即生效
            AppThemeStore.setPalette(AppAccentPalette.SAKURA_PINK, repo)
            assertEquals(GamangaPalettes.DarkStandard, AppThemeStore.currentColors())
            AppThemeStore.setMode(AppThemeMode.LIGHT, repo)
            assertEquals(GamangaPalettes.SakuraPinkLight, AppThemeStore.currentColors())

            // 固定亮色或固定深色下，系统明暗变化不再影响当前主题
            AppThemeStore.setMode(AppThemeMode.DARK, repo)
            AppThemeStore.updateSystemDark(false)
            assertEquals(GamangaPalettes.DarkStandard, AppThemeStore.currentColors())

            // 从仓库重新加载可恢复持久化状态，非法值回退默认值
            repo.setPref(AppThemeStore.PREF_THEME_MODE, AppThemeMode.LIGHT.key)
            repo.setPref(AppThemeStore.PREF_ACCENT_PALETTE, AppAccentPalette.PURE_WHITE.key)
            AppThemeStore.loadFrom(repo)
            assertEquals(AppThemeMode.LIGHT, AppThemeStore.mode.value)
            assertEquals(AppAccentPalette.PURE_WHITE, AppThemeStore.palette.value)
            assertEquals(GamangaPalettes.PureWhiteLight, AppThemeStore.currentColors())

            repo.setPref(AppThemeStore.PREF_THEME_MODE, "invalid-mode")
            repo.setPref(AppThemeStore.PREF_ACCENT_PALETTE, "invalid-palette")
            AppThemeStore.loadFrom(repo)
            assertEquals(AppThemeMode.SYSTEM, AppThemeStore.mode.value)
            assertEquals(AppAccentPalette.SKY_BLUE, AppThemeStore.palette.value)
        } finally {
            AppThemeStore.setMode(AppThemeMode.SYSTEM)
            AppThemeStore.setPalette(AppAccentPalette.SKY_BLUE)
            AppThemeStore.updateSystemDark(false)
        }
    }

    @Test
    fun `settings config codec and resetGeneral handle theme preferences`() {
        val db = GamangaDatabaseFactory.create(temp.newFile("theme-codec.db").toPath())
        val sourceRepo = LibraryRepository(db)
        val targetDb = GamangaDatabaseFactory.create(temp.newFile("theme-codec-target.db").toPath())
        val targetRepo = LibraryRepository(targetDb)
        try {
            AppThemeStore.setMode(AppThemeMode.DARK, sourceRepo)
            AppThemeStore.setPalette(AppAccentPalette.MINT_GREEN, sourceRepo)

            val json = SettingsConfigCodec.exportFromRepository(sourceRepo)
            val report = SettingsConfigCodec.importToRepository(targetRepo, json)
            assertEquals(2, report.appliedCount)
            assertEquals(AppThemeMode.DARK.key, targetRepo.getPref(AppThemeStore.PREF_THEME_MODE))
            assertEquals(AppAccentPalette.MINT_GREEN.key, targetRepo.getPref(AppThemeStore.PREF_ACCENT_PALETTE))
            assertEquals(AppThemeMode.DARK, AppThemeStore.mode.value)
            assertEquals(AppAccentPalette.MINT_GREEN, AppThemeStore.palette.value)

            SettingsSectionDefaults.resetGeneral(targetRepo)
            assertEquals(AppThemeMode.SYSTEM.key, targetRepo.getPref(AppThemeStore.PREF_THEME_MODE))
            assertEquals(AppAccentPalette.SKY_BLUE.key, targetRepo.getPref(AppThemeStore.PREF_ACCENT_PALETTE))
            assertEquals(AppThemeMode.SYSTEM, AppThemeStore.mode.value)
            assertEquals(AppAccentPalette.SKY_BLUE, AppThemeStore.palette.value)
        } finally {
            AppThemeStore.setMode(AppThemeMode.SYSTEM)
            AppThemeStore.setPalette(AppAccentPalette.SKY_BLUE)
            AppThemeStore.updateSystemDark(false)
        }
    }

    private fun contrastRatio(fg: Color, bg: Color): Float {
        val l1 = fg.luminance()
        val l2 = bg.luminance()
        return (max(l1, l2) + 0.05f) / (min(l1, l2) + 0.05f)
    }
}
