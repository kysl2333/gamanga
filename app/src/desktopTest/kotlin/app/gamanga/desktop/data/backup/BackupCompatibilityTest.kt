package app.gamanga.desktop.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.core.AppVersion
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.WebDavEntry
import app.gamanga.desktop.db.GamangaDatabase
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupCompatibilityTest {

    private fun newDb(): GamangaDatabase {
        val props = Properties().apply {
            put("foreign_keys", "true")
            put("busy_timeout", "5000")
        }
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, props)
        GamangaDatabase.Schema.create(driver)
        return GamangaDatabase(driver)
    }

    private fun zipBackupJson(json: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.putNextEntry(ZipEntry(BackupManager.ENTRY_NAME))
            zos.write(json.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return out.toByteArray()
    }

    private fun unzipBackupJson(zip: ByteArray): String {
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name == BackupManager.ENTRY_NAME) {
                    return zis.readBytes().toString(Charsets.UTF_8)
                }
            }
        }
        error("ZIP 缺少 ${BackupManager.ENTRY_NAME}")
    }

    @Test
    fun exactVersionBackup_writesBaselineMetadataAndRestoresAsExact() = runTest {
        val sourceDb = newDb()
        val sourceRepo = LibraryRepository(sourceDb)
        val sourceMgr = BackupManager(sourceDb, sourceRepo)

        sourceDb.mangaQueries.insertManga(
            id = "m-exact",
            title = "同版本测试漫画",
            source = "KOMGA",
            sourceMangaId = "1001",
            coverUrl = null,
            coverColorHex = null,
            author = "作者A",
            addedAt = 1000L,
        )
        sourceDb.mangaQueries.upsertPref("reduceMotion", "1")

        val zip = sourceMgr.exportBackup()
        val root = Json.parseToJsonElement(unzipBackupJson(zip)).jsonObject
        assertEquals(BackupCompatibility.MIN_COMPATIBLE_FORMAT_VERSION, root["minCompatibleVersion"]!!.jsonPrimitive.content.toLong())
        assertEquals(BackupCompatibility.COMPAT_BASELINE, root["compatBaseline"]!!.jsonPrimitive.content)
        assertEquals(AppVersion.VERSION, root["appVersion"]!!.jsonPrimitive.content)

        val targetDb = newDb()
        val targetRepo = LibraryRepository(targetDb)
        val targetMgr = BackupManager(targetDb, targetRepo)
        val report = targetMgr.restoreBackup(zip, skipDeviceLocalPrefs = true)

        assertEquals(1, report.mangaCount)
        assertEquals(BackupCompatibilityMode.EXACT, report.compatibility.mode)
        assertNull(report.compatibility.summaryText())
    }

    @Test
    fun legacyPreBaselineBackup_restoresAsBackwardCompatibleWithMissingCapabilities() = runTest {
        val legacyJson = """
            {
              "format": "${BackupManager.FORMAT_NAME}",
              "version": 1,
              "createdAt": 1700000000000,
              "manga": [
                {
                  "id": "m-old",
                  "title": "旧版书架漫画",
                  "source": "plugin:legacy_demo",
                  "sourceMangaId": "old-1",
                  "addedAt": 1700000000000
                }
              ],
              "chapters": [],
              "progress": [],
              "prefs": [
                {"key": "reduceMotion", "value": "1"}
              ]
            }
        """.trimIndent()

        val db = newDb()
        val repo = LibraryRepository(db)
        val mgr = BackupManager(db, repo)
        val report = mgr.restoreBackup(zipBackupJson(legacyJson), skipDeviceLocalPrefs = true)

        assertEquals(1, report.mangaCount)
        assertEquals(BackupCompatibilityMode.BACKWARD_COMPATIBLE, report.compatibility.mode)
        assertTrue("categories" in report.compatibility.missingCapabilities)
        assertTrue("bookmarks" in report.compatibility.missingCapabilities)
        val summary = assertNotNull(report.compatibility.summaryText())
        assertTrue(summary.contains(BackupCompatibility.COMPAT_BASELINE))
        assertEquals("旧版书架漫画", db.mangaQueries.selectAllManga().executeAsList().single().title)
    }

    @Test
    fun futureCompatibleBackup_downgradesGracefullyAndReportsSkippedCapabilities() = runTest {
        val futureJson = """
            {
              "format": "${BackupManager.FORMAT_NAME}",
              "version": 2,
              "minCompatibleVersion": 1,
              "compatBaseline": "1.5",
              "appVersion": "2.0.0",
              "capabilities": ["manga", "chapters", "progress", "categories", "bookmarks", "prefs", "readingStats", "aiGlossary"],
              "createdAt": 1800000000000,
              "manga": [
                "invalid-non-object-entry",
                {
                  "id": "m-future",
                  "title": "未来版本漫画",
                  "source": "plugin:legacy_demo",
                  "sourceMangaId": "fut-1",
                  "addedAt": 1800000000000
                }
              ],
              "chapters": [],
              "progress": [],
              "prefs": [],
              "readingStats": {
                "totalMinutes": 320,
                "streakDays": 7
              },
              "aiGlossary": [
                {"term": "勇者", "translation": "Hero"}
              ]
            }
        """.trimIndent()

        val db = newDb()
        val repo = LibraryRepository(db)
        val mgr = BackupManager(db, repo)
        val report = mgr.restoreBackup(zipBackupJson(futureJson), skipDeviceLocalPrefs = true)

        assertEquals(1, report.mangaCount)
        assertEquals(BackupCompatibilityMode.FORWARD_COMPATIBLE_PARTIAL, report.compatibility.mode)
        assertEquals("2.0.0", report.compatibility.sourceAppVersion)
        assertEquals(listOf("readingStats", "aiGlossary"), report.compatibility.skippedCapabilities)
        val summary = assertNotNull(report.compatibility.summaryText())
        assertTrue(summary.contains("v2.0.0"))
        assertTrue(summary.contains("readingStats"))
        assertTrue(summary.contains("aiGlossary"))
    }

    @Test
    fun breakingFutureBackup_isRejectedWithClearException() = runTest {
        val breakingExplicit = """
            {
              "format": "${BackupManager.FORMAT_NAME}",
              "version": 3,
              "minCompatibleVersion": 2,
              "compatBaseline": "2.0",
              "appVersion": "3.0.0",
              "createdAt": 1900000000000,
              "manga": [],
              "chapters": [],
              "progress": [],
              "prefs": []
            }
        """.trimIndent()
        val breakingImplicit = """
            {
              "format": "${BackupManager.FORMAT_NAME}",
              "version": 2,
              "createdAt": 1900000000000,
              "manga": [],
              "chapters": [],
              "progress": [],
              "prefs": []
            }
        """.trimIndent()

        val ex1 = assertFailsWith<BackupFormatException> {
            parseBackupSnapshotJson(breakingExplicit)
        }
        assertTrue(ex1.message?.contains("最低需要 v2") == true)

        assertFailsWith<BackupFormatException> {
            parseBackupSnapshotJson(breakingImplicit)
        }

        val info = BackupCompatibility.evaluateSnapshot(
            BackupSnapshot(version = 3L, minCompatibleVersion = 2L, sourceAppVersion = "3.0.0"),
        )
        assertEquals(BackupCompatibilityMode.INCOMPATIBLE, info.mode)
        assertEquals("备份版本不兼容，请先升级应用", info.summaryText())
    }

    @Test
    fun webDavTwoWayMerge_preservesRemoteUnknownExtensionsLosslessly() = runTest {
        val remoteJson = """
            {
              "format": "${BackupManager.FORMAT_NAME}",
              "version": 2,
              "minCompatibleVersion": 1,
              "compatBaseline": "1.5",
              "appVersion": "2.0.0",
              "capabilities": ["manga", "chapters", "progress", "categories", "bookmarks", "prefs", "readingStats"],
              "createdAt": 1800000000000,
              "manga": [
                {
                  "id": "m-remote",
                  "title": "云端新版漫画",
                  "source": "plugin:legacy_demo",
                  "sourceMangaId": "rem-1",
                  "addedAt": 1800000000000
                }
              ],
              "chapters": [],
              "progress": [],
              "prefs": [],
              "readingStats": {
                "totalMinutes": 320,
                "streakDays": 7
              }
            }
        """.trimIndent()

        val db = newDb()
        val repo = LibraryRepository(db)
        val mgr = BackupManager(db, repo)
        db.mangaQueries.insertManga(
            id = "m-local",
            title = "本地旧版漫画",
            source = "KOMGA",
            sourceMangaId = "loc-1",
            coverUrl = null,
            coverColorHex = null,
            author = null,
            addedAt = 1750000000000L,
        )

        val remoteFiles = mutableMapOf(
            BackupManager.LATEST_BACKUP_NAME to zipBackupJson(remoteJson),
        )
        val transport = object : BackupManager.WebDavSyncTransport {
            override suspend fun ensureBackupDir(): Boolean = true
            override suspend fun listBackups(): List<WebDavEntry> = remoteFiles.map { (name, bytes) ->
                WebDavEntry(name = name, sizeBytes = bytes.size.toLong(), lastModified = "Mon, 01 Jan 2026 00:00:00 GMT")
            }
            override suspend fun downloadBackup(fileName: String): ByteArray =
                remoteFiles[fileName] ?: error("missing $fileName")
            override suspend fun backupPrev(latestName: String, prevName: String): Boolean {
                remoteFiles[latestName]?.let { remoteFiles[prevName] = it }
                return true
            }
            override suspend fun uploadBackup(fileName: String, bytes: ByteArray): Boolean {
                remoteFiles[fileName] = bytes
                return true
            }
        }

        val firstReport = mgr.syncWithTransport(transport)
        assertTrue(firstReport.remoteExisted)
        assertTrue(firstReport.uploadedMerged)
        assertEquals(2, firstReport.totalMangaCount)
        assertEquals(BackupCompatibilityMode.FORWARD_COMPATIBLE_PARTIAL, firstReport.compatibility.mode)
        assertEquals(listOf("readingStats"), firstReport.compatibility.skippedCapabilities)

        val localIds = db.mangaQueries.selectAllManga().executeAsList().map { it.id }.toSet()
        assertEquals(setOf("m-local", "m-remote"), localIds)

        val pushedJson = unzipBackupJson(remoteFiles[BackupManager.LATEST_BACKUP_NAME]!!)
        val pushedRoot = Json.parseToJsonElement(pushedJson).jsonObject
        assertEquals(2L, pushedRoot["version"]!!.jsonPrimitive.content.toLong())
        assertEquals(1L, pushedRoot["minCompatibleVersion"]!!.jsonPrimitive.content.toLong())
        val pushedStats = assertNotNull(pushedRoot["readingStats"]?.jsonObject)
        assertEquals(320, pushedStats["totalMinutes"]!!.jsonPrimitive.int)
        assertEquals(7, pushedStats["streakDays"]!!.jsonPrimitive.int)

        val pushedSnapshot = parseBackupSnapshotJson(pushedJson)
        assertTrue("readingStats" in pushedSnapshot.capabilities)
        assertTrue("readingStats" in pushedSnapshot.unknownExtensions)

        // 收敛后再次同步不应重复回推
        val secondReport = mgr.syncWithTransport(transport)
        assertFalse(secondReport.uploadedMerged)
    }

    @Test
    fun settingsConfigCodec_supportsForwardDowngradeAndRejectsBreakingVersion() {
        val exported = SettingsConfigCodec.encodeSettingsJson(mapOf("reduceMotion" to "1"))
        val exportedRoot = Json.parseToJsonElement(exported).jsonObject
        assertEquals(1, exportedRoot["minCompatibleSchemaVersion"]!!.jsonPrimitive.int)
        assertEquals(BackupCompatibility.COMPAT_BASELINE, exportedRoot["compatBaseline"]!!.jsonPrimitive.content)
        assertEquals(AppVersion.VERSION, exportedRoot["appVersion"]!!.jsonPrimitive.content)

        val exactPlan = SettingsConfigCodec.decodeSettingsJson(exported)
        assertEquals(BackupCompatibilityMode.EXACT, exactPlan.compatibility.mode)
        assertNull(exactPlan.compatibility.summaryText())
        assertEquals("1", exactPlan.accepted["reduceMotion"])

        val legacySettings = """
            {
              "schemaVersion": 1,
              "type": "${SettingsConfigCodec.TYPE_TAG}",
              "prefs": { "reduceMotion": "1" }
            }
        """.trimIndent()
        val legacyPlan = SettingsConfigCodec.decodeSettingsJson(legacySettings)
        assertEquals(BackupCompatibilityMode.BACKWARD_COMPATIBLE, legacyPlan.compatibility.mode)
        assertNotNull(legacyPlan.compatibility.summaryText())

        val futureCompatible = """
            {
              "schemaVersion": 2,
              "minCompatibleSchemaVersion": 1,
              "compatBaseline": "1.5",
              "appVersion": "1.6.0",
              "type": "${SettingsConfigCodec.TYPE_TAG}",
              "prefs": {
                "reduceMotion": "1",
                "futureReaderRibbon": "1"
              }
            }
        """.trimIndent()
        val forwardPlan = SettingsConfigCodec.decodeSettingsJson(futureCompatible)
        assertEquals(BackupCompatibilityMode.FORWARD_COMPATIBLE_PARTIAL, forwardPlan.compatibility.mode)
        assertEquals("1", forwardPlan.accepted["reduceMotion"])
        assertEquals(listOf("futureReaderRibbon"), forwardPlan.skippedKeys)
        assertEquals(listOf("futureReaderRibbon"), forwardPlan.compatibility.skippedCapabilities)
        assertTrue(assertNotNull(forwardPlan.compatibility.summaryText()).contains("v1.6.0"))

        val breakingExplicit = """
            {
              "schemaVersion": 3,
              "minCompatibleSchemaVersion": 2,
              "type": "${SettingsConfigCodec.TYPE_TAG}",
              "prefs": { "reduceMotion": "1" }
            }
        """.trimIndent()
        assertFailsWith<IllegalArgumentException> {
            SettingsConfigCodec.decodeSettingsJson(breakingExplicit)
        }

        val breakingImplicit = """
            {
              "schemaVersion": 99,
              "type": "${SettingsConfigCodec.TYPE_TAG}",
              "prefs": { "reduceMotion": "1" }
            }
        """.trimIndent()
        assertFailsWith<IllegalArgumentException> {
            SettingsConfigCodec.decodeSettingsJson(breakingImplicit)
        }
    }

    @Test
    fun syncTombstonesField_isOptionalForOlderBackupsAndRoundTripsWhenPresent() {
        val withoutTombstones = BackupSnapshot(
            manga = listOf(BackupMangaRecord("k:1", "旧版漫画", "plugin:legacy_demo", "1", null, null, null, 100L)),
        )
        val encodedPlain = encodeBackupSnapshotJson(withoutTombstones).toString(Charsets.UTF_8)
        val encodedPlainObj = kotlinx.serialization.json.Json.parseToJsonElement(encodedPlain)
            as kotlinx.serialization.json.JsonObject
        assertFalse(encodedPlainObj.containsKey("syncTombstones"), "无墓碑时应省略可选顶层字段保持旧版兼容")
        val decodedPlain = parseBackupSnapshotJson(encodedPlain)
        assertTrue(decodedPlain.syncTombstones.isEmpty())

        val withTombstones = withoutTombstones.copy(
            syncTombstones = listOf(
                BackupSyncTombstoneRecord(LibraryRepository.SYNC_ENTITY_FAVORITE, "k:1", 0, 5_000L),
                BackupSyncTombstoneRecord(LibraryRepository.SYNC_ENTITY_TAG, "sci-fi", 0, 6_000L),
            ),
        )
        val encodedWith = encodeBackupSnapshotJson(withTombstones).toString(Charsets.UTF_8)
        val decodedWith = parseBackupSnapshotJson(encodedWith)
        assertEquals(2, decodedWith.syncTombstones.size)
        assertEquals(withTombstones.syncTombstones, decodedWith.syncTombstones)
    }
}
