package app.gamanga.desktop.core.stats

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

enum class StatsTimeRange(val label: String) {
    TODAY("今天"),
    WEEK("7 天"),
    MONTH("月份"),
    YEAR("年份"),
}

enum class StatsSourceScope(
    val label: String,
    val subtitle: String,
) {
    ALL("全局", "本地书库、局域网与线上源合并统计"),
    LOCAL_AND_LAN("本地与局域网", "本地漫画与局域网自建书库统计"),
    ONLINE("线上源", "在线插件源阅读统计"),
}

data class DailyReadingLogEntry(
    val day: String,
    val mangaId: String,
    val seconds: Long,
    val pagesRead: Long,
    val chaptersCompleted: Long,
    val lastReadAt: Long,
    val updatedAt: Long,
)

data class MangaReadingDetail(
    val mangaId: String,
    val title: String,
    val coverUrl: String?,
    val coverColorHex: String?,
    val source: String,
    val inLibrary: Boolean,
    val existsInDb: Boolean = true,
    val seconds: Long,
    val pagesRead: Long,
    val chaptersCompleted: Long,
    val lastReadAt: Long,
)

data class StatsChartBucket(
    val key: String,
    val label: String,
    val shortLabel: String,
    val startDay: String,
    val endDay: String,
    val seconds: Long,
    val pagesRead: Long,
    val chaptersCompleted: Long,
    val isToday: Boolean = false,
    val isCurrentPeriod: Boolean = false,
)

data class PeriodReadingReport(
    val range: StatsTimeRange,
    val anchorDate: LocalDate,
    val periodTitle: String,
    val totalSeconds: Long,
    val previousPeriodSeconds: Long,
    val totalPages: Long,
    val totalChapters: Long,
    val activeDays: Int,
    val totalDaysInPeriod: Int,
    val streakDays: Int,
    val buckets: List<StatsChartBucket>,
    val defaultSelectedBucketKey: String?,
    val detailByBucket: Map<String, List<MangaReadingDetail>>,
    val periodRanking: List<MangaReadingDetail>,
    val scope: StatsSourceScope = StatsSourceScope.ALL,
)

fun computeStreakDays(activeDays: Set<LocalDate>, today: LocalDate): Int {
    if (activeDays.isEmpty()) return 0
    var cursor = when {
        today in activeDays -> today
        today.minusDays(1) in activeDays -> today.minusDays(1)
        else -> return 0
    }
    var count = 0
    while (cursor in activeDays) {
        count++
        cursor = cursor.minusDays(1)
    }
    return count
}

fun formatReadingDuration(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0L)
    if (safe == 0L) return "0 分钟"
    if (safe < 60L) return "< 1 分钟"
    val totalMinutes = safe / 60L
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return when {
        hours <= 0L -> "$minutes 分钟"
        minutes == 0L -> "$hours 小时"
        else -> "$hours 小时 $minutes 分"
    }
}

fun formatReadingDurationCompact(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0L)
    if (safe == 0L) return "0m"
    if (safe < 60L) return "<1m"
    val minutes = safe / 60L
    return if (minutes < 60L) {
        "${minutes}m"
    } else {
        val hours = safe / 3600.0
        if (hours >= 10.0) "${hours.toInt()}h" else String.format(java.util.Locale.US, "%.1fh", hours)
    }
}

fun formatDayShort(day: LocalDate): String =
    day.format(DateTimeFormatter.ofPattern("M/d"))

fun formatDayChineseWeekday(day: LocalDate): String = when (day.dayOfWeek.value) {
    1 -> "周一"
    2 -> "周二"
    3 -> "周三"
    4 -> "周四"
    5 -> "周五"
    6 -> "周六"
    else -> "周日"
}

fun formatRelativeDelta(currentSeconds: Long, previousSeconds: Long, unitLabel: String): String {
    val diff = currentSeconds - previousSeconds
    if (previousSeconds <= 0L && currentSeconds <= 0L) return "与${unitLabel}持平"
    if (previousSeconds <= 0L) return "较${unitLabel}新增 ${formatReadingDuration(currentSeconds)}"
    if (diff == 0L) return "与${unitLabel}持平"
    val absText = formatReadingDuration(kotlin.math.abs(diff))
    return if (diff > 0L) "较${unitLabel}多 $absText" else "较${unitLabel}少 $absText"
}

fun daysBetweenInclusive(start: LocalDate, end: LocalDate): Int =
    (ChronoUnit.DAYS.between(start, end).toInt() + 1).coerceAtLeast(1)
