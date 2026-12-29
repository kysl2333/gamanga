package app.gamanga.desktop.model

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 阅读设置。
 *
 * 这些断言锁住的是**用户能感知的约束**：非法/缺失的 prefs 值不能让阅读器崩或出现怪值，
 * 缩放必须落在可用区间（0.4×~4.0×，两种模式通用——页模式的缩放现在直接作用在图片上，
 * 见 修复）。滚轮手势与布局计算见 ReaderGesturesTest。
 */
class ReaderSettingsTest {

    @Test
    fun `missing prefs fall back to defaults`() {
        assertEquals(ReaderMode.VERTICAL, ReaderMode.of(null), "没设置过就该是竖向连续")
        assertEquals(ReaderDirection.LTR, ReaderDirection.of(null))
        assertEquals(1.0f, ReaderSettings().zoom)
    }

    @Test
    fun `garbage prefs fall back to defaults`() {
        // prefs 是纯文本，历史版本/手改都可能留下不认识的值
        assertEquals(ReaderMode.VERTICAL, ReaderMode.of("SOMETHING_ELSE"))
        assertEquals(ReaderDirection.LTR, ReaderDirection.of(""))
    }

    @Test
    fun `known prefs are honoured`() {
        ReaderMode.entries.forEach { assertEquals(it, ReaderMode.of(it.name)) }
        ReaderDirection.entries.forEach { assertEquals(it, ReaderDirection.of(it.name)) }
    }

    @Test
    fun `zoom clamps at both ends`() {
        var s = ReaderSettings()
        repeat(40) { s = s.zoomIn() }
        assertEquals(ReaderSettings.ZOOM_MAX, s.zoom, "放大不能超过上限")

        s = ReaderSettings()
        repeat(20) { s = s.zoomOut() }
        assertEquals(ReaderSettings.ZOOM_MIN, s.zoom, "缩小不能低于下限")
    }

    @Test
    fun `scaleZoom uses constant multiplicative ratio across zoom levels`() {
        val from1 = ReaderSettings.scaleZoom(1.0f, 1f)
        val from2 = ReaderSettings.scaleZoom(2.0f, 1f)
        assertEquals(ReaderSettings.ZOOM_FACTOR_PER_STEP, from1 / 1.0f, 0.01f)
        assertEquals(ReaderSettings.ZOOM_FACTOR_PER_STEP, from2 / 2.0f, 0.01f)
        // 高倍率下单步增量必须大于低倍率，避免放大后变慢
        kotlin.test.assertTrue((from2 - 2.0f) > (from1 - 1.0f))
        assertEquals(ReaderSettings.ZOOM_MAX, ReaderSettings.scaleZoom(5.0f, 2f))
        assertEquals(ReaderSettings.ZOOM_MIN, ReaderSettings.scaleZoom(0.45f, -2f))
    }

    @Test
    fun `zoom round trips through prefs string`() {
        // 存的是 Float.toString()，读回必须还原（否则每次启动缩放都会漂）
        val z = 1.3f
        assertEquals(z, z.toString().toFloatOrNull())
    }

    @Test
    fun `doublePageGapDp clamps to 0 to 50 range`() {
        assertEquals(0, ReaderSettings().doublePageGapDp)
        assertEquals(0, ReaderSettings.normalizeDoublePageGap(-5))
        assertEquals(0, ReaderSettings.normalizeDoublePageGap(0))
        assertEquals(12, ReaderSettings.normalizeDoublePageGap(12))
        assertEquals(50, ReaderSettings.normalizeDoublePageGap(50))
        assertEquals(50, ReaderSettings.normalizeDoublePageGap(99))
    }

    @Test
    fun `antiMoire defaults to enabled and parses three modes`() {
        assertEquals(AntiMoireMode.AUTO, ReaderSettings().antiMoireMode)
        assertEquals(true, ReaderSettings().antiMoire)
        assertEquals(AntiMoireMode.OFF, AntiMoireMode.of("0"))
        assertEquals(AntiMoireMode.AUTO, AntiMoireMode.of("1"))
        assertEquals(AntiMoireMode.FORCE, AntiMoireMode.of("2"))
        assertEquals(AntiMoireMode.AUTO, AntiMoireMode.of(null))
        assertEquals("reader.antiMoire", ReaderSettings.KEY_ANTI_MOIRE)
        assertEquals("reader.mangaAntiMoire.", ReaderSettings.KEY_MANGA_ANTI_MOIRE_PREFIX)
    }

    @Test
    fun `rightClickAction defaults to magnifier and round trips all modes`() {
        assertEquals(ReaderRightClickAction.MAGNIFIER, ReaderRightClickAction.of(null))
        assertEquals(ReaderRightClickAction.MAGNIFIER, ReaderRightClickAction.of("UNKNOWN"))
        ReaderRightClickAction.entries.forEach { action ->
            assertEquals(action, ReaderRightClickAction.of(action.name))
        }
        assertEquals("reader.rightClickAction", ReaderSettings.KEY_RIGHT_CLICK_ACTION)
        kotlin.test.assertTrue(
            ReaderSettings.KEY_RIGHT_CLICK_ACTION in app.gamanga.desktop.data.backup.SettingsConfigCodec.ALLOWLIST_KEYS,
        )
    }
}
