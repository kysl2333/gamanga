package app.gamanga.desktop.ui.stats

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.stats.MangaReadingDetail
import app.gamanga.desktop.core.stats.PeriodReadingReport
import app.gamanga.desktop.core.stats.StatsChartBucket
import app.gamanga.desktop.core.stats.StatsTimeRange
import app.gamanga.desktop.core.stats.formatReadingDuration
import app.gamanga.desktop.core.stats.formatReadingDurationCompact
import app.gamanga.desktop.core.stats.formatRelativeDelta
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.ReaderTarget
import app.gamanga.desktop.ui.RemoteImage
import app.gamanga.desktop.ui.detail.DetailHost
import app.gamanga.desktop.ui.detail.rememberDetailHostState
import app.gamanga.desktop.ui.shell.DockReservedHeight
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

@Composable
fun StatsScreen(
    repository: LibraryRepository,
    downloadManager: DownloadManager,
    onRead: (ReaderTarget) -> Unit,
    onOpenBrowser: (url: String, domain: String) -> Unit,
) {
    val statsVersion by repository.statsVersion.collectAsState()
    var selectedRange by remember { mutableStateOf(StatsTimeRange.TODAY) }
    var anchorDate by remember { mutableStateOf(LocalDate.now()) }
    var report by remember { mutableStateOf<PeriodReadingReport?>(null) }
    var selectedBucketKey by remember { mutableStateOf<String?>(null) }
    var statusToast by remember { mutableStateOf<String?>(null) }
    val detailHostState = rememberDetailHostState(repository, downloadManager)
    val scope = rememberCoroutineScope()

    LaunchedEffect(statusToast) {
        if (statusToast != null) {
            delay(2_400)
            statusToast = null
        }
    }

    LaunchedEffect(selectedRange, anchorDate, statsVersion) {
        val loaded = withContext(Dispatchers.IO) {
            repository.queryReadingStatsReport(
                range = selectedRange,
                anchorDate = anchorDate,
                today = LocalDate.now(),
            )
        }
        report = loaded
        if (selectedBucketKey == null || loaded.buckets.none { it.key == selectedBucketKey }) {
            selectedBucketKey = loaded.defaultSelectedBucketKey
        }
    }

    fun openMangaReader(item: MangaReadingDetail) {
        val srcType = runCatching { SourceType.valueOf(item.source) }.getOrNull() ?: SourceType.LOCAL
        if (!item.existsInDb && srcType == SourceType.LOCAL) {
            statusToast = "该作品已从书库移除"
            return
        }
        val sourceMangaId = item.mangaId.substringAfter(':', item.mangaId)
        scope.launch {
            val (chapters, progress) = withContext(Dispatchers.IO) {
                repository.sourceChaptersOf(item.mangaId) to repository.progressOf(item.mangaId)
            }
            if (chapters.isEmpty()) {
                detailHostState.open(
                    manga = SourceManga(
                        sourceId = sourceMangaId,
                        title = item.title,
                        coverUrl = item.coverUrl,
                        author = null,
                    ),
                    type = srcType,
                )
                return@launch
            }
            val idx = progress?.let { pr ->
                chapters.indexOfFirst { "${item.mangaId}#${it.id}" == pr.chapterId }
            } ?: -1
            onRead(
                ReaderTarget(
                    type = srcType,
                    sourceMangaId = sourceMangaId,
                    title = item.title,
                    chapters = chapters,
                    startIndex = if (idx >= 0) idx else 0,
                    localMangaId = item.mangaId,
                    coverUrl = item.coverUrl,
                ),
            )
        }
    }

    fun openMangaDetail(item: MangaReadingDetail) {
        val srcType = runCatching { SourceType.valueOf(item.source) }.getOrNull() ?: SourceType.LOCAL
        if (!item.existsInDb && srcType == SourceType.LOCAL) {
            statusToast = "该作品已从书库移除"
            return
        }
        val sourceMangaId = item.mangaId.substringAfter(':', item.mangaId)
        detailHostState.open(
            manga = SourceManga(
                sourceId = sourceMangaId,
                title = item.title,
                coverUrl = item.coverUrl,
                author = null,
            ),
            type = srcType,
        )
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 40.dp,
                end = 40.dp,
                top = 36.dp,
                bottom = DockReservedHeight + 28.dp,
            ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item(key = "stats_content") {
                // CONSTRAINT: widthIn 必须置于 fillMaxWidth 之前，否则 fillMaxWidth 先锁定 minWidth=maxWidth 会使 max 约束失效。
                Column(
                    modifier = Modifier
                        .widthIn(max = 1200.dp)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    StatsHeader(
                        selectedRange = selectedRange,
                        anchorDate = anchorDate,
                        periodTitle = report?.periodTitle ?: "",
                        onSelectRange = { next ->
                            selectedRange = next
                            anchorDate = LocalDate.now()
                            selectedBucketKey = null
                        },
                        onShiftPeriod = { delta ->
                            anchorDate = when (selectedRange) {
                                StatsTimeRange.TODAY -> anchorDate.plusDays(delta.toLong())
                                StatsTimeRange.WEEK -> anchorDate.plusDays(delta.toLong() * 7L)
                                StatsTimeRange.MONTH -> anchorDate.plusMonths(delta.toLong())
                                StatsTimeRange.YEAR -> anchorDate.plusYears(delta.toLong())
                            }.coerceAtMost(LocalDate.now())
                            selectedBucketKey = null
                        },
                        onResetToday = {
                            anchorDate = LocalDate.now()
                            selectedBucketKey = null
                        },
                    )

                    val current = report
                    if (current != null) {
                        StatsKpiBentoRow(report = current)

                        val activeBucket = current.buckets.firstOrNull { it.key == selectedBucketKey }
                            ?: current.buckets.firstOrNull { it.key == current.defaultSelectedBucketKey }
                        val activeDetails = activeBucket?.let { current.detailByBucket[it.key] }.orEmpty()

                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            val wide = maxWidth >= 680.dp
                            if (wide) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    StatsChartBentoCard(
                                        report = current,
                                        selectedKey = activeBucket?.key,
                                        onSelectBucket = { selectedBucketKey = it },
                                        modifier = Modifier.weight(1.38f),
                                    )
                                    StatsDetailBentoCard(
                                        bucket = activeBucket,
                                        items = activeDetails,
                                        onOpenDetail = ::openMangaDetail,
                                        onOpenReader = ::openMangaReader,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    StatsChartBentoCard(
                                        report = current,
                                        selectedKey = activeBucket?.key,
                                        onSelectBucket = { selectedBucketKey = it },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    StatsDetailBentoCard(
                                        bucket = activeBucket,
                                        items = activeDetails,
                                        onOpenDetail = ::openMangaDetail,
                                        onOpenReader = ::openMangaReader,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }

                        StatsRankingBentoCard(
                            periodTitle = current.periodTitle,
                            items = current.periodRanking,
                            onOpenDetail = ::openMangaDetail,
                            onOpenReader = ::openMangaReader,
                        )
                    }
                }
            }
        }

        val toast = statusToast
        if (toast != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = DockReservedHeight + 18.dp)
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                MixText(
                    text = toast,
                    color = Tokens.Color.TextPrimary,
                    fontSize = 12.sp,
                    style = Tokens.Type.Caption.copy(weight = FontWeight.Medium).toTextStyle(),
                )
            }
        }

        DetailHost(
            state = detailHostState,
            repository = repository,
            downloadManager = downloadManager,
            onRead = onRead,
            onOpenBrowser = onOpenBrowser,
        )
    }
}

@Composable
private fun StatsHeader(
    selectedRange: StatsTimeRange,
    anchorDate: LocalDate,
    periodTitle: String,
    onSelectRange: (StatsTimeRange) -> Unit,
    onShiftPeriod: (Int) -> Unit,
    onResetToday: () -> Unit,
) {
    val today = LocalDate.now()
    val canGoForward = when (selectedRange) {
        StatsTimeRange.TODAY -> anchorDate.isBefore(today)
        StatsTimeRange.WEEK -> anchorDate.isBefore(today)
        StatsTimeRange.MONTH -> anchorDate.year < today.year || (anchorDate.year == today.year && anchorDate.monthValue < today.monthValue)
        StatsTimeRange.YEAR -> anchorDate.year < today.year
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            MixText(
                text = "阅读统计中心",
                color = Tokens.Color.TextPrimary,
                fontSize = Tokens.Type.Title.size,
                style = Tokens.Type.Title.toTextStyle(),
            )
            MixText(
                text = "本地书库、局域网与线上源合并统计",
                color = Tokens.Color.TextTertiary,
                fontSize = Tokens.Type.Caption.size,
                style = Tokens.Type.Caption.toTextStyle(),
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PeriodStepButton(label = "‹", enabled = true, onClick = { onShiftPeriod(-1) })
                MixText(
                    text = periodTitle.ifBlank { selectedRange.label },
                    color = Tokens.Color.TextPrimary,
                    fontSize = 12.sp,
                    style = Tokens.Type.Caption.copy(weight = FontWeight.Medium).toTextStyle()
                        .copy(fontFeatureSettings = "tnum"),
                    modifier = Modifier.padding(horizontal = 6.dp),
                )
                PeriodStepButton(label = "›", enabled = canGoForward, onClick = { onShiftPeriod(1) })
                if (canGoForward) {
                    PeriodStepButton(label = "今", enabled = true, onClick = onResetToday)
                }
            }

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatsTimeRange.entries.forEach { range ->
                    RangeSegmentPill(
                        label = range.label,
                        selected = range == selectedRange,
                        onClick = { onSelectRange(range) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PeriodStepButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg = if (hovered && enabled) Tokens.Color.BgSunken else Color.Transparent
    Box(
        modifier = Modifier
            .size(24.dp)
            .clip(CircleShape)
            .background(bg)
            .then(if (enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .hoverable(interaction)
            .clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = label,
            color = if (enabled) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary.copy(alpha = 0.4f),
            fontSize = 13.sp,
            style = Tokens.Type.Caption.copy(weight = FontWeight.Medium).toTextStyle(),
        )
    }
}

@Composable
private fun RangeSegmentPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        targetValue = when {
            selected -> Tokens.Color.Accent
            hovered -> Tokens.Color.BgSunken
            else -> Color.Transparent
        },
        animationSpec = Tokens.Motion.tweenOrSnap(150, reduced),
        label = "statsRangeBg",
    )
    val fg by animateColorAsState(
        targetValue = if (selected) Tokens.Color.OnAccent else Tokens.Color.TextSecondary,
        animationSpec = Tokens.Motion.tweenOrSnap(150, reduced),
        label = "statsRangeFg",
    )
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(bg)
            .pointerHoverIcon(PointerIcon.Hand)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = label,
            color = fg,
            fontSize = 12.sp,
            style = Tokens.Type.Caption.copy(weight = if (selected) FontWeight.SemiBold else FontWeight.Medium).toTextStyle(),
        )
    }
}

@Composable
private fun StatsKpiBentoRow(report: PeriodReadingReport) {
    val today = LocalDate.now()
    val heroTitle = when (report.range) {
        StatsTimeRange.TODAY -> if (report.anchorDate == today) "今日阅读时长" else "${report.periodTitle}时长"
        StatsTimeRange.WEEK -> if (report.anchorDate == today) "近 7 天阅读时长" else "${report.periodTitle} 阅读时长"
        StatsTimeRange.MONTH -> if (report.anchorDate.year == today.year && report.anchorDate.monthValue == today.monthValue) "本月阅读时长" else "${report.periodTitle} 阅读时长"
        StatsTimeRange.YEAR -> if (report.anchorDate.year == today.year) "本年阅读时长" else "${report.periodTitle} 阅读时长"
    }
    val deltaUnit = when (report.range) {
        StatsTimeRange.TODAY -> if (report.anchorDate == today) "昨日" else "前一日"
        StatsTimeRange.WEEK -> "上个 7 天"
        StatsTimeRange.MONTH -> "上月"
        StatsTimeRange.YEAR -> "去年"
    }
    val deltaText = formatRelativeDelta(report.totalSeconds, report.previousPeriodSeconds, deltaUnit)

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 主时长卡片：干净纯色主题卡，不加角落圆圈装饰
        Column(
            modifier = Modifier
                .weight(1.38f)
                .clip(RoundedCornerShape(16.dp))
                .background(Tokens.Color.Accent)
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            MixText(
                text = heroTitle,
                color = Tokens.Color.OnAccent.copy(alpha = 0.84f),
                fontSize = 11.sp,
                style = Tokens.Type.Micro.copy(weight = FontWeight.Medium).toTextStyle(),
            )
            MixText(
                text = formatReadingDuration(report.totalSeconds),
                color = Tokens.Color.OnAccent,
                fontSize = 24.sp,
                style = Tokens.Type.Title.copy(size = 24.sp, weight = FontWeight.Bold).toTextStyle()
                    .copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            MixText(
                text = deltaText,
                color = Tokens.Color.OnAccent.copy(alpha = 0.88f),
                fontSize = 11.sp,
                style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        BentoStatCard(
            label = "累计翻页",
            value = report.totalPages.toString(),
            unit = "页",
            subText = if (report.activeDays > 0) "日均 ${report.totalPages / report.activeDays} 页" else "暂无翻页记录",
            modifier = Modifier.weight(1f),
        )

        BentoStatCard(
            label = "完结章节",
            value = report.totalChapters.toString(),
            unit = "话",
            subText = "自然读完统计",
            modifier = Modifier.weight(1f),
        )

        if (report.range == StatsTimeRange.TODAY || report.range == StatsTimeRange.WEEK) {
            BentoStatCard(
                label = "连续阅读",
                value = report.streakDays.toString(),
                unit = "天",
                subText = "本周期活跃 ${report.activeDays} 天",
                modifier = Modifier.weight(1f),
            )
        } else {
            BentoStatCard(
                label = "活跃天数",
                value = report.activeDays.toString(),
                unit = "/ ${report.totalDaysInPeriod} 天",
                subText = "当前连续 ${report.streakDays} 天",
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun BentoStatCard(
    label: String,
    value: String,
    unit: String,
    subText: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        MixText(
            text = label,
            color = Tokens.Color.TextTertiary,
            fontSize = 11.sp,
            style = Tokens.Type.Micro.copy(weight = FontWeight.Medium).toTextStyle(),
        )
        Row(verticalAlignment = Alignment.Bottom) {
            MixText(
                text = value,
                color = Tokens.Color.TextPrimary,
                fontSize = 22.sp,
                style = Tokens.Type.Title.copy(size = 22.sp, weight = FontWeight.Bold).toTextStyle()
                    .copy(fontFeatureSettings = "tnum"),
                modifier = Modifier.alignByBaseline(),
            )
            Spacer(Modifier.width(4.dp))
            MixText(
                text = unit,
                color = Tokens.Color.TextTertiary,
                fontSize = 12.sp,
                style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
                modifier = Modifier.alignByBaseline(),
            )
        }
        MixText(
            text = subText,
            color = Tokens.Color.TextSecondary,
            fontSize = 11.sp,
            style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun StatsChartBentoCard(
    report: PeriodReadingReport,
    selectedKey: String?,
    onSelectBucket: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val chartTitle = when (report.range) {
        StatsTimeRange.TODAY -> "近 7 天阅读趋势"
        StatsTimeRange.WEEK -> "每日阅读分布"
        StatsTimeRange.MONTH -> "${report.periodTitle} · 阅读日历"
        StatsTimeRange.YEAR -> "${report.periodTitle} · 月度分布"
    }
    val chartHint = when (report.range) {
        StatsTimeRange.MONTH -> "点击日期查看当日明细"
        StatsTimeRange.YEAR -> "点击月份查看当月明细"
        else -> "点击柱条切换右侧阅读明细"
    }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            MixText(
                text = chartTitle,
                color = Tokens.Color.TextPrimary,
                fontSize = 14.sp,
                style = Tokens.Type.Subtitle.copy(size = 14.sp, weight = FontWeight.SemiBold).toTextStyle(),
            )
            MixText(
                text = chartHint,
                color = Tokens.Color.TextTertiary,
                fontSize = 11.sp,
                style = Tokens.Type.Micro.toTextStyle(),
            )
        }

        if (report.range == StatsTimeRange.MONTH) {
            MonthHeatmapGrid(
                anchorDate = report.anchorDate,
                buckets = report.buckets,
                selectedKey = selectedKey,
                onSelectBucket = onSelectBucket,
            )
        } else {
            InteractiveBarChart(
                buckets = report.buckets,
                selectedKey = selectedKey,
                onSelectBucket = onSelectBucket,
            )
        }
    }
}

@Composable
private fun InteractiveBarChart(
    buckets: List<StatsChartBucket>,
    selectedKey: String?,
    onSelectBucket: (String) -> Unit,
) {
    val reduced = LocalReduceMotion.current
    val maxSeconds = remember(buckets) { buckets.maxOfOrNull { it.seconds }?.coerceAtLeast(1L) ?: 1L }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(248.dp),
        horizontalArrangement = Arrangement.spacedBy(if (buckets.size > 8) 5.dp else 10.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        buckets.forEach { bucket ->
            key(bucket.key) {
            val selected = bucket.key == selectedKey
            val interaction = remember { MutableInteractionSource() }
            val hovered by interaction.collectIsHoveredAsState()
            val ratio = if (bucket.seconds <= 0L) 0.04f else (bucket.seconds.toFloat() / maxSeconds.toFloat()).coerceIn(0.08f, 1f)
            val animatedRatio by animateFloatAsState(
                targetValue = ratio,
                animationSpec = Tokens.Motion.tweenOrSnap(280, reduced, Tokens.Motion.DrawerEasing),
                label = "barRatio_${bucket.key}",
            )
            val barColor by animateColorAsState(
                targetValue = when {
                    selected -> Tokens.Color.Accent
                    hovered && bucket.seconds > 0L -> Tokens.Color.Accent.copy(alpha = 0.72f)
                    bucket.seconds > 0L -> Tokens.Color.Accent.copy(alpha = 0.34f)
                    hovered -> Tokens.Color.BgSunken
                    else -> Tokens.Color.BorderHairline
                },
                animationSpec = Tokens.Motion.tweenOrSnap(150, reduced),
                label = "barColor_${bucket.key}",
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(10.dp))
                    .pointerHoverIcon(PointerIcon.Hand)
                    .hoverable(interaction)
                    .clickable(interactionSource = interaction, indication = null) { onSelectBucket(bucket.key) }
                    .padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Bottom,
            ) {
                MixText(
                    text = if (bucket.seconds > 0L) formatReadingDurationCompact(bucket.seconds) else "",
                    color = if (selected) Tokens.Color.AccentText else Tokens.Color.TextTertiary,
                    fontSize = 10.sp,
                    style = Tokens.Type.Micro.copy(size = 10.sp, weight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                        .toTextStyle().copy(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                )
                Spacer(Modifier.height(6.dp))
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(if (buckets.size > 8) 0.72f else 0.54f)
                            .fillMaxHeight(animatedRatio)
                            .clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp, bottomStart = 4.dp, bottomEnd = 4.dp))
                            .background(barColor),
                    )
                }
                Spacer(Modifier.height(8.dp))
                MixText(
                    text = bucket.shortLabel,
                    color = when {
                        selected -> Tokens.Color.TextPrimary
                        bucket.isToday -> Tokens.Color.AccentText
                        else -> Tokens.Color.TextSecondary
                    },
                    fontSize = 11.sp,
                    style = Tokens.Type.Micro.copy(weight = if (selected || bucket.isToday) FontWeight.SemiBold else FontWeight.Normal).toTextStyle(),
                    maxLines = 1,
                )
            }
            }
        }
    }
}

@Composable
private fun MonthHeatmapGrid(
    anchorDate: LocalDate,
    buckets: List<StatsChartBucket>,
    selectedKey: String?,
    onSelectBucket: (String) -> Unit,
) {
    val firstDay = anchorDate.withDayOfMonth(1)
    val leadingBlanks = (firstDay.dayOfWeek.value - 1).coerceIn(0, 6)
    val maxSeconds = remember(buckets) { buckets.maxOfOrNull { it.seconds }?.coerceAtLeast(1L) ?: 1L }
    val cells: List<StatsChartBucket?> = List(leadingBlanks) { null } + buckets
    val rows = cells.chunked(7)

    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            listOf("一", "二", "三", "四", "五", "六", "日").forEach { wd ->
                MixText(
                    text = wd,
                    color = Tokens.Color.TextTertiary,
                    fontSize = 11.sp,
                    style = Tokens.Type.Micro.toTextStyle().copy(textAlign = TextAlign.Center),
                    modifier = Modifier.weight(1f),
                )
            }
        }

        rows.forEach { weekRow ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                for (col in 0 until 7) {
                    val bucket = weekRow.getOrNull(col)
                    if (bucket == null) {
                        Spacer(Modifier.weight(1f).height(34.dp))
                    } else {
                        val selected = bucket.key == selectedKey
                        val intensity = if (bucket.seconds <= 0L) 0f else (bucket.seconds.toFloat() / maxSeconds.toFloat()).coerceIn(0.15f, 1f)
                        val cellBg = when {
                            bucket.seconds <= 0L -> Tokens.Color.BgBase
                            intensity < 0.35f -> Tokens.Color.Accent.copy(alpha = 0.20f)
                            intensity < 0.70f -> Tokens.Color.Accent.copy(alpha = 0.48f)
                            else -> Tokens.Color.Accent.copy(alpha = 0.85f)
                        }
                        val textColor = when {
                            intensity >= 0.70f -> Tokens.Color.OnAccent
                            selected -> Tokens.Color.TextPrimary
                            else -> Tokens.Color.TextSecondary
                        }
                        val borderColor = when {
                            selected -> Tokens.Color.TextPrimary
                            bucket.isToday -> Tokens.Color.Accent
                            else -> Tokens.Color.BorderHairline
                        }
                        val interaction = remember { MutableInteractionSource() }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(34.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(cellBg)
                                .border(if (selected || bucket.isToday) 1.5.dp else 1.dp, borderColor, RoundedCornerShape(8.dp))
                                .pointerHoverIcon(PointerIcon.Hand)
                                .hoverable(interaction)
                                .clickable(interactionSource = interaction, indication = null) { onSelectBucket(bucket.key) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                MixText(
                                    text = bucket.shortLabel,
                                    color = textColor,
                                    fontSize = 11.sp,
                                    style = Tokens.Type.Micro.copy(weight = if (selected || bucket.isToday) FontWeight.SemiBold else FontWeight.Normal)
                                        .toTextStyle().copy(fontFeatureSettings = "tnum"),
                                )
                                if (bucket.seconds > 0L) {
                                    MixText(
                                        text = formatReadingDurationCompact(bucket.seconds),
                                        color = textColor.copy(alpha = 0.85f),
                                        fontSize = 9.sp,
                                        style = Tokens.Type.Micro.copy(size = 9.sp).toTextStyle()
                                            .copy(fontFeatureSettings = "tnum"),
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatsDetailBentoCard(
    bucket: StatsChartBucket?,
    items: List<MangaReadingDetail>,
    onOpenDetail: (MangaReadingDetail) -> Unit,
    onOpenReader: (MangaReadingDetail) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                MixText(
                    text = bucket?.let { "${it.label} · 阅读明细" } ?: "阅读明细",
                    color = Tokens.Color.TextPrimary,
                    fontSize = 14.sp,
                    style = Tokens.Type.Subtitle.copy(size = 14.sp, weight = FontWeight.SemiBold).toTextStyle(),
                )
                if (bucket != null) {
                    MixText(
                        text = "${formatReadingDuration(bucket.seconds)} · ${bucket.pagesRead} 页 · ${bucket.chaptersCompleted} 话",
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.sp,
                        style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
                    )
                }
            }
        }

        if (items.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(148.dp),
                contentAlignment = Alignment.Center,
            ) {
                val emptyText = if (bucket != null && bucket.seconds > 0L) {
                    "当日历史汇总 ${formatReadingDuration(bucket.seconds)}（升级前无分作品明细）"
                } else {
                    "该时段暂无阅读记录"
                }
                MixText(
                    text = emptyText,
                    color = Tokens.Color.TextTertiary,
                    fontSize = 12.sp,
                    style = Tokens.Type.Caption.toTextStyle(),
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items.take(5).forEach { item ->
                    key(item.mangaId) {
                        StatsDetailMangaRow(
                            item = item,
                            onOpenDetail = { onOpenDetail(item) },
                            onOpenReader = { onOpenReader(item) },
                        )
                    }
                }
                if (items.size > 5) {
                    MixText(
                        text = "还有 ${items.size - 5} 部，详见下方排行",
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.sp,
                        style = Tokens.Type.Micro.toTextStyle(),
                        modifier = Modifier.padding(top = 2.dp, start = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun StatsDetailMangaRow(
    item: MangaReadingDetail,
    onOpenDetail: () -> Unit,
    onOpenReader: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val rowBg = if (hovered) Tokens.Color.BgSunken else Tokens.Color.BgBase

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(rowBg)
            .pointerHoverIcon(PointerIcon.Hand)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onOpenDetail)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val coverColor = item.coverColorHex?.toLongOrNull(16)?.let { Color(it) } ?: Tokens.Color.BgSunken
        val srcType = remember(item.source) {
            runCatching { SourceType.valueOf(item.source) }.getOrNull() ?: SourceType.LOCAL
        }
        var localCover by remember(item.coverUrl) {
            mutableStateOf(CoverCache.peekLocalUri(item.coverUrl))
        }
        LaunchedEffect(item.coverUrl, srcType) {
            if (localCover == null && !item.coverUrl.isNullOrBlank()) {
                localCover = CoverCache.resolve(item.coverUrl, srcType)
            }
        }
        val displayCover = localCover ?: item.coverUrl
        Box(
            modifier = Modifier
                .size(width = 32.dp, height = 42.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(coverColor),
        ) {
            if (!displayCover.isNullOrBlank()) {
                RemoteImage(
                    url = displayCover,
                    contentDescription = item.title,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    maxDecodeSide = ImageCache.COVER_MAX_SIDE,
                    mediaAccess = CoverCache.mediaAccessFor(displayCover, srcType),
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            MixText(
                text = item.title,
                color = Tokens.Color.TextPrimary,
                fontSize = 13.sp,
                style = Tokens.Type.Body.copy(size = 13.sp, weight = FontWeight.Medium).toTextStyle(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            MixText(
                text = "${formatReadingDuration(item.seconds)} · ${item.pagesRead} 页" +
                    if (item.chaptersCompleted > 0L) " · 完结 ${item.chaptersCompleted} 话" else "",
                color = Tokens.Color.TextTertiary,
                fontSize = 11.sp,
                style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (item.existsInDb || srcType != SourceType.LOCAL) {
            val btnInteraction = remember { MutableInteractionSource() }
            val btnHovered by btnInteraction.collectIsHoveredAsState()
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(if (btnHovered) Tokens.Color.Accent else Tokens.Color.Accent.copy(alpha = 0.14f))
                    .pointerHoverIcon(PointerIcon.Hand)
                    .hoverable(btnInteraction)
                    .clickable(interactionSource = btnInteraction, indication = null, onClick = onOpenReader)
                    .padding(horizontal = 12.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                MixText(
                    text = "阅读",
                    color = if (btnHovered) Tokens.Color.OnAccent else Tokens.Color.AccentText,
                    fontSize = 11.sp,
                    style = Tokens.Type.Micro.copy(weight = FontWeight.SemiBold).toTextStyle(),
                )
            }
        }
    }
}

@Composable
private fun StatsRankingBentoCard(
    periodTitle: String,
    items: List<MangaReadingDetail>,
    onOpenDetail: (MangaReadingDetail) -> Unit,
    onOpenReader: (MangaReadingDetail) -> Unit,
) {
    val maxSeconds = remember(items) { items.maxOfOrNull { it.seconds }?.coerceAtLeast(1L) ?: 1L }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            MixText(
                text = "$periodTitle · 阅读排行",
                color = Tokens.Color.TextPrimary,
                fontSize = 14.sp,
                style = Tokens.Type.Subtitle.copy(size = 14.sp, weight = FontWeight.SemiBold).toTextStyle(),
            )
            MixText(
                text = if (items.isNotEmpty()) "共 ${items.size} 部作品" else "",
                color = Tokens.Color.TextTertiary,
                fontSize = 11.sp,
                style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
            )
        }

        if (items.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(72.dp),
                contentAlignment = Alignment.Center,
            ) {
                MixText(
                    text = "当前周期还没有作品阅读记录，打开任意漫画阅读后将自动计入",
                    color = Tokens.Color.TextTertiary,
                    fontSize = 12.sp,
                    style = Tokens.Type.Caption.toTextStyle(),
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items.take(10).forEachIndexed { idx, item ->
                    key(item.mangaId) {
                    val rank = idx + 1
                    val ratio = (item.seconds.toFloat() / maxSeconds.toFloat()).coerceIn(0.06f, 1f)
                    val interaction = remember { MutableInteractionSource() }
                    val hovered by interaction.collectIsHoveredAsState()
                    val rowBg = if (hovered) Tokens.Color.BgSunken else Tokens.Color.BgBase
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(rowBg)
                            .pointerHoverIcon(PointerIcon.Hand)
                            .hoverable(interaction)
                            .clickable(interactionSource = interaction, indication = null) { onOpenDetail(item) }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(if (rank <= 3) Tokens.Color.Accent.copy(alpha = 0.16f) else Color.Transparent),
                            contentAlignment = Alignment.Center,
                        ) {
                            MixText(
                                text = rank.toString(),
                                color = if (rank <= 3) Tokens.Color.AccentText else Tokens.Color.TextTertiary,
                                fontSize = 11.sp,
                                style = Tokens.Type.Micro.copy(weight = FontWeight.SemiBold).toTextStyle()
                                    .copy(fontFeatureSettings = "tnum"),
                            )
                        }

                        val coverColor = item.coverColorHex?.toLongOrNull(16)?.let { Color(it) } ?: Tokens.Color.BgSunken
                        val srcType = remember(item.source) {
                            runCatching { SourceType.valueOf(item.source) }.getOrNull() ?: SourceType.LOCAL
                        }
                        var localCover by remember(item.coverUrl) {
                            mutableStateOf(CoverCache.peekLocalUri(item.coverUrl))
                        }
                        LaunchedEffect(item.coverUrl, srcType) {
                            if (localCover == null && !item.coverUrl.isNullOrBlank()) {
                                localCover = CoverCache.resolve(item.coverUrl, srcType)
                            }
                        }
                        val displayCover = localCover ?: item.coverUrl
                        Box(
                            modifier = Modifier
                                .size(width = 30.dp, height = 40.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(coverColor),
                        ) {
                            if (!displayCover.isNullOrBlank()) {
                                RemoteImage(
                                    url = displayCover,
                                    contentDescription = item.title,
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Crop,
                                    maxDecodeSide = ImageCache.COVER_MAX_SIDE,
                                    mediaAccess = CoverCache.mediaAccessFor(displayCover, srcType),
                                )
                            }
                        }

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                MixText(
                                    text = item.title,
                                    color = Tokens.Color.TextPrimary,
                                    fontSize = 13.sp,
                                    style = Tokens.Type.Body.copy(size = 13.sp, weight = FontWeight.Medium).toTextStyle(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(10.dp))
                                MixText(
                                    text = "${formatReadingDuration(item.seconds)} · ${item.pagesRead} 页" +
                                        if (item.chaptersCompleted > 0L) " · ${item.chaptersCompleted} 话" else "",
                                    color = Tokens.Color.TextSecondary,
                                    fontSize = 11.sp,
                                    style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                                    .background(Tokens.Color.BorderHairline),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(ratio)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                                        .background(Tokens.Color.Accent.copy(alpha = if (rank <= 3) 0.85f else 0.45f)),
                                )
                            }
                        }

                        if (item.existsInDb || srcType != SourceType.LOCAL) {
                            val readBtnInteraction = remember { MutableInteractionSource() }
                            val readBtnHovered by readBtnInteraction.collectIsHoveredAsState()
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                                    .background(if (readBtnHovered) Tokens.Color.Accent else Tokens.Color.Accent.copy(alpha = 0.14f))
                                    .pointerHoverIcon(PointerIcon.Hand)
                                    .hoverable(readBtnInteraction)
                                    .clickable(interactionSource = readBtnInteraction, indication = null) { onOpenReader(item) }
                                    .padding(horizontal = 12.dp, vertical = 5.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                MixText(
                                    text = "阅读",
                                    color = if (readBtnHovered) Tokens.Color.OnAccent else Tokens.Color.AccentText,
                                    fontSize = 11.sp,
                                    style = Tokens.Type.Micro.copy(weight = FontWeight.SemiBold).toTextStyle(),
                                )
                            }
                        }
                    }
                    }
                }
            }
        }
    }
}
