package app.gamanga.desktop.core.translate

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.db.GamangaDatabase
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalOcrRecognizerTierMigrationTest {

    @Test
    fun `unimplemented recognizer tier is hidden from selectable lists and migrated on load and save`() = runBlocking {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        val db = GamangaDatabase(driver)
        val repository = LibraryRepository(db)

        // 可见扩展包清单与可选识别器档位仅暴露已实现的 PP-OCR
        assertTrue(LocalOcrPluginCatalog.packs.none { it.id == LocalOcrPackId.OCR_HAYAI_V27_QUANT })
        assertEquals(listOf(OcrRecognizerTier.PPOCR_V6_SMALL), OcrRecognizerTier.selectableEntries)
        assertFalse(OcrRecognizerTier.HAYAI_V27_QUANT.implemented)

        // 历史配置曾保存 Hayai 档位：加载时自动迁移到 PP-OCRv6 并回写持久化
        repository.setPref(LocalOcrSettings.KEY_RECOGNIZER_TIER, OcrRecognizerTier.HAYAI_V27_QUANT.id)
        val loaded = LocalOcrStore.loadFrom(repository)
        assertEquals(OcrRecognizerTier.PPOCR_V6_SMALL, loaded.recognizerTier)

        var persisted: String? = null
        repeat(40) {
            persisted = repository.getPref(LocalOcrSettings.KEY_RECOGNIZER_TIER)
            if (persisted == OcrRecognizerTier.PPOCR_V6_SMALL.id) return@repeat
            delay(25)
        }
        assertEquals(OcrRecognizerTier.PPOCR_V6_SMALL.id, persisted)

        // 直接保存未实现档位时也会规范化为已实现默认档位
        LocalOcrStore.save(loaded.copy(recognizerTier = OcrRecognizerTier.HAYAI_V27_QUANT), repository)
        assertEquals(OcrRecognizerTier.PPOCR_V6_SMALL, LocalOcrStore.settings.value.recognizerTier)
        assertEquals(
            OcrRecognizerTier.PPOCR_V6_SMALL,
            LocalOcrClient.resolveEffectiveRecognizerTier(LocalOcrSettings(recognizerTier = OcrRecognizerTier.HAYAI_V27_QUANT)),
        )
    }
}
