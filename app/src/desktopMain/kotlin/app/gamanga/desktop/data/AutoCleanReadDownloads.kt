package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.model.SourceType

/** 已完成离线下载章节的自动清理候选条目。 */
data class CompletedDownloadAutoCleanRow(
    val id: String,
    val mangaId: String,
    val chapterId: String,
    val source: String,
    val totalBytes: Long,
    val downloadUpdatedAt: Long,
    val isRead: Boolean,
    val readAt: Long,
    val lastOpenedAt: Long,
    val hasBookmark: Boolean,
)

/** 清理执行报告。 */
data class AutoCleanReport(
    val deletedChapters: Int,
    val freedBytes: Long,
)

/**
 * 已读章节超过 N 天自动清理离线下载缓存（带五重安全护栏）。
 *
 * 1. 仅处理已开启开关或手动触发场景；
 * 2. 仅清理 `DownloadManager` 中已完成缓存（不触碰本地源 `LOCAL` 与书库浏览器文件）；
 * 3. 仅清理 `chapter.isRead == true` 且有效已读时间戳距今满 [retentionDays] 天的章节；
 * 4. 默认保护含书签的章节（可由用户显式关闭保护）；
 * 5. 跳过当前阅读器窗口正在阅读的活跃章节。
 */
object AutoCleanReadDownloads {
    const val PREF_ENABLED = "download.autoCleanRead.enabled"
    const val PREF_DAYS = "download.autoCleanRead.days"
    const val PREF_INCLUDE_BOOKMARKED = "download.autoCleanRead.includeBookmarked"

    const val DEFAULT_DAYS = 7
    val DAY_OPTIONS = listOf(3, 7, 14, 30)
    private const val DAY_MS = 86_400_000L

    fun normalizeRetentionDays(raw: Int?): Int {
        val value = raw ?: DEFAULT_DAYS
        return if (value in DAY_OPTIONS) value else value.coerceIn(1, 365)
    }

    fun selectExpiredReadDownloads(
        candidates: List<CompletedDownloadAutoCleanRow>,
        retentionDays: Int,
        includeBookmarked: Boolean,
        activeReaderChapterIds: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<CompletedDownloadAutoCleanRow> {
        val safeDays = normalizeRetentionDays(retentionDays)
        val thresholdMs = safeDays * DAY_MS
        return candidates.filter { row ->
            if (row.source == SourceType.LOCAL.name) return@filter false
            if (!row.isRead) return@filter false
            if (!includeBookmarked && row.hasBookmark) return@filter false
            if (row.id in activeReaderChapterIds) return@filter false

            val effectiveReadAt = maxOf(row.readAt, row.lastOpenedAt, row.downloadUpdatedAt)
            if (effectiveReadAt <= 0L) return@filter false
            (nowMs - effectiveReadAt) >= thresholdMs
        }
    }

    fun runCleanup(
        repository: LibraryRepository,
        downloadManager: DownloadManager,
        activeReaderChapterIds: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
    ): AutoCleanReport {
        val days = normalizeRetentionDays(repository.getPref(PREF_DAYS)?.toIntOrNull())
        val includeBookmarked = repository.getPref(PREF_INCLUDE_BOOKMARKED) == "1"
        val candidates = repository.completedDownloadsForAutoClean()
        val expired = selectExpiredReadDownloads(
            candidates = candidates,
            retentionDays = days,
            includeBookmarked = includeBookmarked,
            activeReaderChapterIds = activeReaderChapterIds,
            nowMs = nowMs,
        )
        if (expired.isEmpty()) return AutoCleanReport(0, 0L)

        var deleted = 0
        var freedBytes = 0L
        expired.forEach { row ->
            downloadManager.delete(row.id)
            deleted++
            freedBytes += row.totalBytes.coerceAtLeast(0L)
        }
        AppLog.i(
            "AutoClean",
            "已清理过期已读离线缓存 $deleted 话（约 ${DownloadManager.formatBytes(freedBytes)}，保留 $days 天）",
        )
        return AutoCleanReport(deleted, freedBytes)
    }
}
