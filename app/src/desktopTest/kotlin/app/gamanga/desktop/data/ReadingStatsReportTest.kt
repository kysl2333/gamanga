package app.gamanga.desktop.data

import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.core.stats.StatsTimeRange
import app.gamanga.desktop.data.backup.BackupDailyReadingLogRecord
import app.gamanga.desktop.data.backup.BackupManager
import app.gamanga.desktop.data.backup.BackupSnapshot
import app.gamanga.desktop.data.backup.encodeBackupSnapshotJson
import app.gamanga.desktop.data.backup.mergeBackupSnapshots
import app.gamanga.desktop.data.backup.parseBackupSnapshotJson
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.SourceManga
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReadingStatsReportTest {

    @Test
    fun statsReportMergesAllSourcesAndCoversAllFourRanges() {
        val dir = Files.createTempDirectory("gamanga-stats-test")
        try {
            val db = GamangaDatabaseFactory.create(dir.resolve("gamanga.db"))
            val repo = LibraryRepository(db)

            val localId = repo.importFromSource(
                type = SourceType.LOCAL,
                manga = SourceManga("l1", "本地漫画A", null, "作者A"),
                chapters = emptyList(),
            )
            val onlineId = repo.importFromSource(
                type = SourceType.KOMIIC,
                manga = SourceManga("o1", "线上漫画B", null, "作者B"),
                chapters = emptyList(),
            )

            val today = LocalDate.of(2026, 12, 17)
            // 今天：本地 + 线上合并统计
            repo.recordReadingActivity(localId, seconds = 600, pagesRead = 24, chaptersCompleted = 1, day = "2026-12-17", nowMs = 2000L)
            repo.recordReadingActivity(onlineId, seconds = 900, pagesRead = 35, chaptersCompleted = 2, day = "2026-12-17", nowMs = 3000L)
            // 昨天：连续阅读
            repo.recordReadingActivity(localId, seconds = 300, pagesRead = 10, chaptersCompleted = 1, day = "2026-12-16", nowMs = 1500L)
            // 升级前仅存在于 readingTime 的老数据（12-10）
            repo.addReadingSeconds(420, day = "2026-12-10")

            val todayReport = repo.queryReadingStatsReport(StatsTimeRange.TODAY, anchorDate = today, today = today)
            assertEquals(1500L, todayReport.totalSeconds)
            assertEquals(300L, todayReport.previousPeriodSeconds)
            assertEquals(59L, todayReport.totalPages)
            assertEquals(3L, todayReport.totalChapters)
            assertEquals(2, todayReport.streakDays)
            assertEquals(2, todayReport.periodRanking.size)
            assertEquals(onlineId, todayReport.periodRanking.first().mangaId)

            val weekReport = repo.queryReadingStatsReport(StatsTimeRange.WEEK, anchorDate = today, today = today)
            assertEquals(1800L, weekReport.totalSeconds)
            assertEquals(7, weekReport.buckets.size)
            assertEquals(2, weekReport.activeDays)

            val monthReport = repo.queryReadingStatsReport(StatsTimeRange.MONTH, anchorDate = today, today = today)
            assertEquals(2220L, monthReport.totalSeconds) // 1500 + 300 + 420 legacy
            assertEquals(31, monthReport.buckets.size)
            assertEquals(3, monthReport.activeDays)

            val yearReport = repo.queryReadingStatsReport(StatsTimeRange.YEAR, anchorDate = today, today = today)
            assertEquals(2220L, yearReport.totalSeconds)
            assertEquals(12, yearReport.buckets.size)
            assertEquals(2220L, yearReport.buckets[11].seconds)

            // 清空统计同时清除 dailyReadingLog 与 readingTime，不触碰书架
            repo.clearReadingTime()
            val afterClear = repo.queryReadingStatsReport(StatsTimeRange.YEAR, anchorDate = today, today = today)
            assertEquals(0L, afterClear.totalSeconds)
            assertEquals(0L, afterClear.totalPages)
            assertEquals(2L, repo.readingStats(today.toString()).libraryCount)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun backupMergeDailyReadingLogsUsesIdempotentMax() = runBlocking {
        val local = BackupSnapshot(
            dailyReadingLogs = listOf(
                BackupDailyReadingLogRecord("2026-12-17", "local:1", seconds = 600, pagesRead = 20, chaptersCompleted = 1, lastReadAt = 100, updatedAt = 100),
            ),
        )
        val remote = BackupSnapshot(
            dailyReadingLogs = listOf(
                BackupDailyReadingLogRecord("2026-12-17", "local:1", seconds = 900, pagesRead = 15, chaptersCompleted = 2, lastReadAt = 200, updatedAt = 200),
                BackupDailyReadingLogRecord("2026-12-16", "komiic:2", seconds = 300, pagesRead = 12, chaptersCompleted = 1, lastReadAt = 50, updatedAt = 50),
            ),
        )

        val result = mergeBackupSnapshots(local, remote, nowMs = 999L)
        assertTrue(result.needsLocalApply)
        assertTrue(result.needsRemotePush)
        assertEquals(2, result.merged.dailyReadingLogs.size)
        val mergedDay17 = result.merged.dailyReadingLogs.first { it.day == "2026-12-17" }
        assertEquals(900L, mergedDay17.seconds)
        assertEquals(20L, mergedDay17.pagesRead)
        assertEquals(2L, mergedDay17.chaptersCompleted)

        // JSON 编解码往返无损
        val roundTrip = parseBackupSnapshotJson(String(encodeBackupSnapshotJson(result.merged), Charsets.UTF_8))
        assertEquals(result.merged.dailyReadingLogs, roundTrip.dailyReadingLogs)

        // 导入真实库并验证幂等落库与 readingTime 同步
        val dir = Files.createTempDirectory("gamanga-stats-backup-test")
        try {
            val db = GamangaDatabaseFactory.create(dir.resolve("gamanga.db"))
            val repo = LibraryRepository(db)
            val manager = BackupManager(db, repo)
            manager.applySnapshotToDatabase(roundTrip, skipDeviceLocalPrefs = false)
            assertEquals(900L, repo.readingStats("2026-12-17").todaySeconds)
            val report = repo.queryReadingStatsReport(StatsTimeRange.WEEK, LocalDate.of(2026, 12, 17), LocalDate.of(2026, 12, 17))
            assertEquals(1200L, report.totalSeconds)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
