package app.gamanga.desktop.ui.stats

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import app.gamanga.desktop.core.stats.MangaReadingDetail
import app.gamanga.desktop.core.stats.PeriodReadingReport
import app.gamanga.desktop.core.stats.StatsChartBucket
import app.gamanga.desktop.core.stats.StatsSourceScope
import app.gamanga.desktop.core.stats.StatsTimeRange
import app.gamanga.desktop.core.stats.formatReadingDuration
import app.gamanga.desktop.core.stats.formatReadingDurationCompact
import app.gamanga.desktop.core.stats.formatRelativeDelta
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.ReaderTarget
import app.gamanga.desktop.ui.RemoteImage
import app.gamanga.desktop.ui.detail.DetailHost
import app.gamanga.desktop.ui.detail.rememberDetailHostState
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.DockReservedHeight
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.popoverEnterMotion
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softDropShadow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.YearMonth

@Composable
fun StatsScreen(
    repository: LibraryRepository,
    downloadManager: DownloadManager,
    onRead: (ReaderTarget) -> Unit,
    onOpenBrowser: (url: String, domain: String) -> Unit,
) {
    val statsVersion by repository.statsVersion.collectAsState()
    var selectedRange by remember { mutableStateOf(repository.lastStatsRange) }
    var selectedScope by remember { mutableStateOf(repository.lastStatsScope) }
    var anchorDate by remember { mutableStateOf(LocalDate.now()) }
    var report by remember {
        val cached = repository.peekCachedReadingStatsReport(
            range = selectedRange,
            anchorDate = anchorDate,
            scope = selectedScope,
        ) ?: repository.peekLatestCachedReadingStatsReport(
            range = selectedRange,
            anchorDate = anchorDate,
            scope = selectedScope,
        )
        mutableStateOf(cached)
    }
    var selectedBucketKey by remember { mutableStateOf(report?.defaultSelectedBucketKey) }
    var statusToast by remember { mutableStateOf<String?>(null) }
    val detailHostState = rememberDetailHostState(repository, downloadManager)
    val scope = rememberCoroutineScope()

    LaunchedEffect(statusToast) {
        if (statusToast != null) {
            delay(2_400)
            statusToast = null
        }
    }

    LaunchedEffect(selectedRange, selectedScope, anchorDate, statsVersion) {
        repository.lastStatsRange = selectedRange
        repository.lastStatsScope = selectedScope
        val today = LocalDate.now()
        val queryAnchor = if (selectedRange == StatsTimeRange.WEEK) today else anchorDate
        val exactCached = repository.peekCachedReadingStatsReport(
            range = selectedRange,
            anchorDate = queryAnchor,
            scope = selectedScope,
            today = today,
        )
        val loaded = exactCached ?: withContext(Dispatchers.IO) {
            repository.queryReadingStatsReport(
                range = selectedRange,
                anchorDate = queryAnchor,
                today = today,
                scope = selectedScope,
            )
        }
        report = loaded
        if (selectedBucketKey == null || loaded.buckets.none { it.key == selectedBucketKey }) {
            selectedBucketKey = loaded.defaultSelectedBucketKey
        }
    }

    fun openMangaReader(item: MangaReadingDetail) {
        val sourceId = SourceId.parse(item.source) ?: SourceId.UNKNOWN
        if (!item.existsInDb && sourceId.isLocal) {
            statusToast = "该作品已从书库移除"
            return
        }
        if (!item.existsInDb && !SourceRegistry.isKnownAndInstalled(sourceId)) {
            statusToast = "源插件未安装，无法打开远端作品"
            return
        }
        val sourceMangaId = LibraryRepository.sourceMangaIdOf(item.mangaId)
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
                    type = sourceId,
                )
                return@launch
            }
            val idx = progress?.let { pr ->
                chapters.indexOfFirst { "${item.mangaId}#${it.id}" == pr.chapterId }
            } ?: -1
            onRead(
                ReaderTarget(
                    type = sourceId,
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
        val sourceId = SourceId.parse(item.source) ?: SourceId.UNKNOWN
        if (!item.existsInDb && sourceId.isLocal) {
            statusToast = "该作品已从书库移除"
            return
        }
        if (!item.existsInDb && !SourceRegistry.isKnownAndInstalled(sourceId)) {
            statusToast = "源插件未安装，无法打开远端作品"
            return
        }
        val sourceMangaId = LibraryRepository.sourceMangaIdOf(item.mangaId)
        detailHostState.open(
            manga = SourceManga(
                sourceId = sourceMangaId,
                title = item.title,
                coverUrl = item.coverUrl,
                author = null,
            ),
            type = sourceId,
        )
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = Tokens.Layout.PagePaddingH,
                end = Tokens.Layout.PagePaddingH,
                top = Tokens.Layout.PageTopInset,
                bottom = DockReservedHeight + 28.dp,
            ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item(key = "stats_content") {
                // CONSTRAINT: widthIn 必须置于 fillMaxWidth 之前，否则 fillMaxWidth 先锁定 minWidth=maxWidth 会使 max 约束失效。
                Column(
                    modifier = Modifier
                        .widthIn(max = Tokens.Layout.WideContentMaxWidth)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    StatsHeader(
                        selectedRange = selectedRange,
                        selectedScope = selectedScope,
                        anchorDate = anchorDate,
                        periodTitle = report?.periodTitle ?: "",
                        onSelectRange = { next ->
                            selectedRange = next
                            anchorDate = LocalDate.now()
                            selectedBucketKey = null
                        },
                        onSelectScope = { next ->
                            selectedScope = next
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
                        onSelectDate = { picked ->
                            anchorDate = picked.coerceAtMost(LocalDate.now())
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
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(IntrinsicSize.Min),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    StatsChartBentoCard(
                                        report = current,
                                        selectedKey = activeBucket?.key,
                                        onSelectBucket = { selectedBucketKey = it },
                                        stretchChart = true,
                                        modifier = Modifier
                                            .weight(1.38f)
                                            .fillMaxHeight(),
                                    )
                                    StatsDetailBentoCard(
                                        bucket = activeBucket,
                                        items = activeDetails,
                                        onOpenDetail = ::openMangaDetail,
                                        onOpenReader = ::openMangaReader,
                                        stretchEmpty = true,
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight(),
                                    )
                                }
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    StatsChartBentoCard(
                                        report = current,
                                        selectedKey = activeBucket?.key,
                                        onSelectBucket = { selectedBucketKey = it },
                                        stretchChart = false,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    StatsDetailBentoCard(
                                        bucket = activeBucket,
                                        items = activeDetails,
                                        onOpenDetail = ::openMangaDetail,
                                        onOpenReader = ::openMangaReader,
                                        stretchEmpty = false,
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
    selectedScope: StatsSourceScope,
    anchorDate: LocalDate,
    periodTitle: String,
    onSelectRange: (StatsTimeRange) -> Unit,
    onSelectScope: (StatsSourceScope) -> Unit,
    onShiftPeriod: (Int) -> Unit,
    onSelectDate: (LocalDate) -> Unit,
    onResetToday: () -> Unit,
) {
    val today = LocalDate.now()
    val canGoForward = when (selectedRange) {
        StatsTimeRange.TODAY -> anchorDate.isBefore(today)
        StatsTimeRange.WEEK -> anchorDate.isBefore(today)
        StatsTimeRange.MONTH -> anchorDate.year < today.year || (anchorDate.year == today.year && anchorDate.monthValue < today.monthValue)
        StatsTimeRange.YEAR -> anchorDate.year < today.year
    }
    var datePickerOpen by remember(selectedRange) { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier.padding(top = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            MixText(
                text = "阅读统计中心",
                color = Tokens.Color.TextPrimary,
                fontSize = Tokens.Type.Title.size,
                style = Tokens.Type.Title.toTextStyle(),
            )
            MixText(
                text = selectedScope.subtitle,
                color = Tokens.Color.TextTertiary,
                fontSize = Tokens.Type.Caption.size,
                style = Tokens.Type.Caption.toTextStyle(),
            )
        }

        Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (selectedRange) {
                    StatsTimeRange.TODAY -> {
                        Box {
                            StatsCalendarTrigger(
                                label = periodTitle.ifBlank { selectedRange.label },
                                active = datePickerOpen,
                                canResetToday = canGoForward,
                                triggerTestTag = "stats-today-date-picker-trigger",
                                onToggle = { datePickerOpen = !datePickerOpen },
                                onResetToday = {
                                    datePickerOpen = false
                                    onResetToday()
                                },
                            )
                            if (datePickerOpen) {
                                TodayDatePickerPopover(
                                    selectedDate = anchorDate,
                                    today = today,
                                    onPick = { picked ->
                                        datePickerOpen = false
                                        onSelectDate(picked)
                                    },
                                    onDismiss = { datePickerOpen = false },
                                )
                            }
                        }
                    }
                    StatsTimeRange.WEEK -> Unit
                    StatsTimeRange.MONTH -> {
                        Box {
                            StatsCalendarTrigger(
                                label = periodTitle.ifBlank { selectedRange.label },
                                active = datePickerOpen,
                                canResetToday = canGoForward,
                                triggerTestTag = "stats-month-picker-trigger",
                                onToggle = { datePickerOpen = !datePickerOpen },
                                onResetToday = {
                                    datePickerOpen = false
                                    onResetToday()
                                },
                            )
                            if (datePickerOpen) {
                                MonthPickerPopover(
                                    selectedDate = anchorDate,
                                    today = today,
                                    onPick = { picked ->
                                        datePickerOpen = false
                                        onSelectDate(picked)
                                    },
                                    onDismiss = { datePickerOpen = false },
                                )
                            }
                        }
                    }
                    StatsTimeRange.YEAR -> {
                        // CONSTRAINT: 「今」按钮置于步进胶囊左侧且年份标签定宽居中，确保连续点击 ‹ / › 时按钮坐标不发生横向漂移。
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (canGoForward) {
                                PeriodStepButton(label = "今", enabled = true, onClick = onResetToday)
                            }
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                                    .background(Tokens.Color.BgElevatedSolid)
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
                                        .copy(fontFeatureSettings = "tnum", textAlign = TextAlign.Center),
                                    maxLines = 1,
                                    modifier = Modifier.width(64.dp),
                                )
                                PeriodStepButton(label = "›", enabled = canGoForward, onClick = { onShiftPeriod(1) })
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                        .background(Tokens.Color.BgElevatedSolid)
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

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.BgElevatedSolid)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatsSourceScope.entries.forEach { scopeOption ->
                    RangeSegmentPill(
                        label = scopeOption.label,
                        selected = scopeOption == selectedScope,
                        onClick = { onSelectScope(scopeOption) },
                        compact = true,
                    )
                }
            }
        }
    }
}

@Composable
private fun StatsCalendarTrigger(
    label: String,
    active: Boolean,
    canResetToday: Boolean,
    triggerTestTag: String,
    onToggle: () -> Unit,
    onResetToday: () -> Unit,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = when {
            active -> Tokens.Color.AccentSoft.compositeOver(Tokens.Color.BgElevatedSolid)
            hovered -> Tokens.Color.BgSunken
            else -> Tokens.Color.BgElevatedSolid
        },
        durationMs = 150,
        reduced = reduced,
    )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (canResetToday) {
            PeriodStepButton(label = "今", enabled = true, onClick = onResetToday)
        }
        Row(
            modifier = Modifier
                .testTag(triggerTestTag)
                .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                .drawBehind { drawRect(bgState.value) }
                .pointerHoverIcon(PointerIcon.Hand)
                .hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null, onClick = onToggle)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = DockIcons.Calendar,
                contentDescription = "选择日期",
                tint = if (active) Tokens.Color.AccentText else Tokens.Color.TextSecondary,
                modifier = Modifier.size(14.dp),
            )
            MixText(
                text = label,
                color = if (active) Tokens.Color.AccentText else Tokens.Color.TextPrimary,
                fontSize = 12.sp,
                style = Tokens.Type.Caption.copy(weight = FontWeight.Medium).toTextStyle()
                    .copy(fontFeatureSettings = "tnum"),
            )
        }
    }
}

@Composable
private fun StatsPickerPopoverShell(
    testTag: String,
    title: String,
    titleWidth: Dp,
    canNext: Boolean,
    quickJumpLabel: String,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onQuickJump: () -> Unit,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val shape = remember { RoundedCornerShape(Tokens.Radius.Card) }
    val popupOffsetY = with(LocalDensity.current) { 42.dp.roundToPx() }
    val popoverBaseBg = Tokens.Color.BgElevatedSolid

    val reduced = LocalReduceMotion.current

    Popup(
        alignment = Alignment.TopEnd,
        offset = IntOffset(0, popupOffsetY),
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            modifier = Modifier
                .popoverEnterMotion(
                    reduced = reduced,
                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 0f),
                    offsetYDp = -4f,
                )
                .width(268.dp)
                .testTag(testTag)
                .softDropShadow(
                    elevation = 16.dp,
                    cornerRadius = Tokens.Radius.Card,
                    color = Color(0x24000000),
                )
                .clip(shape)
                .background(popoverBaseBg)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    PeriodStepButton(label = "‹", enabled = true, onClick = onPrev)
                    MixText(
                        text = title,
                        color = Tokens.Color.TextPrimary,
                        fontSize = 13.sp,
                        style = Tokens.Type.Body.copy(size = 13.sp, weight = FontWeight.SemiBold)
                            .toTextStyle().copy(fontFeatureSettings = "tnum", textAlign = TextAlign.Center),
                        maxLines = 1,
                        modifier = Modifier.width(titleWidth),
                    )
                    PeriodStepButton(label = "›", enabled = canNext, onClick = onNext)
                }
                StatsPickerQuickJumpButton(
                    label = quickJumpLabel,
                    baseBg = popoverBaseBg,
                    onClick = onQuickJump,
                )
            }
            content()
        }
    }
}

@Composable
private fun StatsPickerQuickJumpButton(
    label: String,
    baseBg: Color,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(
                if (hovered) Tokens.Color.AccentSoft.compositeOver(baseBg)
                else baseBg.copy(alpha = 0f),
            )
            .pointerHoverIcon(PointerIcon.Hand)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        MixText(
            text = label,
            color = Tokens.Color.AccentText,
            fontSize = 11.5.sp,
            style = Tokens.Type.Caption.copy(weight = FontWeight.Medium).toTextStyle(),
        )
    }
}

@Composable
private fun StatsPickerCell(
    label: String,
    isSelected: Boolean,
    isCurrent: Boolean,
    isFuture: Boolean,
    height: Dp,
    shape: Shape,
    fontSize: androidx.compose.ui.unit.TextUnit,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val reduced = LocalReduceMotion.current
    val baseBg = Tokens.Color.BgElevatedSolid
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val cellBgState = rememberPacedColorState(
        targetValue = when {
            isSelected -> Tokens.Color.Accent
            !isFuture && hovered -> Tokens.Color.BgSunken.compositeOver(baseBg)
            isCurrent -> Tokens.Color.AccentSoft.compositeOver(baseBg)
            else -> baseBg.copy(alpha = 0f)
        },
        durationMs = 120,
        reduced = reduced,
    )
    val cellFg = when {
        isSelected -> Tokens.Color.OnAccent
        isFuture -> Tokens.Color.TextTertiary.copy(alpha = 0.32f)
        isCurrent -> Tokens.Color.AccentText
        else -> Tokens.Color.TextPrimary
    }
    Box(
        modifier = modifier
            .height(height)
            .clip(shape)
            .drawBehind { drawRect(cellBgState.value) }
            .then(if (!isFuture) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .hoverable(interaction, enabled = !isFuture)
            .clickable(
                enabled = !isFuture,
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = label,
            color = cellFg,
            fontSize = fontSize,
            style = Tokens.Type.Caption.copy(
                weight = if (isSelected || isCurrent) FontWeight.SemiBold else FontWeight.Normal,
            ).toTextStyle().copy(fontFeatureSettings = "tnum"),
        )
    }
}

@Composable
private fun MonthPickerPopover(
    selectedDate: LocalDate,
    today: LocalDate,
    onPick: (LocalDate) -> Unit,
    onDismiss: () -> Unit,
) {
    var displayYear by remember(selectedDate) { mutableStateOf(selectedDate.year) }
    val todayMonth = YearMonth.from(today)
    val selectedMonth = YearMonth.from(selectedDate)
    val canNextYear = displayYear < today.year
    val monthRows = remember { (1..12).chunked(4) }
    val cellShape = remember { RoundedCornerShape(10.dp) }

    StatsPickerPopoverShell(
        testTag = "stats-month-picker-popover",
        title = "$displayYear 年",
        titleWidth = 72.dp,
        canNext = canNextYear,
        quickJumpLabel = "本月",
        onPrev = { displayYear -= 1 },
        onNext = { if (canNextYear) displayYear += 1 },
        onQuickJump = { onPick(today) },
        onDismiss = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            monthRows.forEach { rowMonths ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    rowMonths.forEach { month ->
                        val ym = YearMonth.of(displayYear, month)
                        key(ym) {
                            StatsPickerCell(
                                label = "${month}月",
                                isSelected = ym == selectedMonth,
                                isCurrent = ym == todayMonth,
                                isFuture = ym.isAfter(todayMonth),
                                height = 36.dp,
                                shape = cellShape,
                                fontSize = 12.sp,
                                modifier = Modifier.weight(1f),
                                onClick = { onPick(ym.atDay(1)) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TodayDatePickerPopover(
    selectedDate: LocalDate,
    today: LocalDate,
    onPick: (LocalDate) -> Unit,
    onDismiss: () -> Unit,
) {
    var displayMonth by remember(selectedDate) { mutableStateOf(YearMonth.from(selectedDate)) }
    val todayMonth = YearMonth.from(today)
    val canNextMonth = displayMonth.isBefore(todayMonth)
    val rows = remember(displayMonth) {
        val firstDay = displayMonth.atDay(1)
        val leadingBlanks = (firstDay.dayOfWeek.value - 1).coerceIn(0, 6)
        val daysInMonth = displayMonth.lengthOfMonth()
        (List(leadingBlanks) { null } + (1..daysInMonth).map { displayMonth.atDay(it) }).chunked(7)
    }

    StatsPickerPopoverShell(
        testTag = "stats-today-date-picker-popover",
        title = "${displayMonth.year} 年 ${displayMonth.monthValue} 月",
        titleWidth = 96.dp,
        canNext = canNextMonth,
        quickJumpLabel = "今天",
        onPrev = { displayMonth = displayMonth.minusMonths(1) },
        onNext = { if (canNextMonth) displayMonth = displayMonth.plusMonths(1) },
        onQuickJump = { onPick(today) },
        onDismiss = onDismiss,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            listOf("一", "二", "三", "四", "五", "六", "日").forEach { wd ->
                MixText(
                    text = wd,
                    color = Tokens.Color.TextTertiary,
                    fontSize = 10.5.sp,
                    style = Tokens.Type.Micro.toTextStyle().copy(textAlign = TextAlign.Center),
                    modifier = Modifier.weight(1f),
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            rows.forEach { week ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    for (col in 0 until 7) {
                        val date = week.getOrNull(col)
                        if (date == null) {
                            Spacer(Modifier.weight(1f).height(30.dp))
                        } else {
                            key(date) {
                                StatsPickerCell(
                                    label = date.dayOfMonth.toString(),
                                    isSelected = date == selectedDate,
                                    isCurrent = date == today,
                                    isFuture = date.isAfter(today),
                                    height = 30.dp,
                                    shape = CircleShape,
                                    fontSize = 11.5.sp,
                                    modifier = Modifier.weight(1f),
                                    onClick = { onPick(date) },
                                )
                            }
                        }
                    }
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
    compact: Boolean = false,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.Accent
            hovered -> Tokens.Color.BgSunken
            else -> Tokens.Color.BgElevatedSolid
        },
        durationMs = 150,
        reduced = reduced,
    )
    val fg by rememberPacedColorState(
        targetValue = if (selected) Tokens.Color.OnAccent else Tokens.Color.TextSecondary,
        durationMs = 150,
        reduced = reduced,
    )
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .drawBehind { drawRect(bgState.value) }
            .pointerHoverIcon(PointerIcon.Hand)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(
                horizontal = if (compact) 12.dp else 14.dp,
                vertical = if (compact) 5.dp else 6.dp,
            ),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = label,
            color = fg,
            fontSize = if (compact) 11.5.sp else 12.sp,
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
    stretchChart: Boolean = false,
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
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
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
                modifier = if (stretchChart) {
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                } else {
                    Modifier.fillMaxWidth()
                },
            )
        } else {
            InteractiveBarChart(
                buckets = report.buckets,
                selectedKey = selectedKey,
                onSelectBucket = onSelectBucket,
                modifier = if (stretchChart) {
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .heightIn(min = 248.dp)
                } else {
                    Modifier
                        .fillMaxWidth()
                        .height(248.dp)
                },
            )
        }
    }
}

@Composable
private fun InteractiveBarChart(
    buckets: List<StatsChartBucket>,
    selectedKey: String?,
    onSelectBucket: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduced = LocalReduceMotion.current
    val maxSeconds = remember(buckets) { buckets.maxOfOrNull { it.seconds }?.coerceAtLeast(1L) ?: 1L }
    val chartSignature = remember(buckets) {
        buckets.firstOrNull()?.key to (buckets.lastOrNull()?.key to buckets.size)
    }
    // CONSTRAINT: 整组柱状图共用单个 Animatable 在 Canvas 绘制阶段计算级联起升，零组合重组、静置 0% GPU。
    val revealAnim = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(chartSignature, reduced) {
        if (reduced) {
            revealAnim.snapTo(1f)
        } else {
            revealAnim.snapTo(0f)
            revealAnim.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = 520,
                    easing = Tokens.Motion.SectionEasing,
                ),
            )
        }
    }

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(if (buckets.size > 8) 5.dp else 10.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        buckets.forEachIndexed { idx, bucket ->
            key(bucket.key) {
            val selected = bucket.key == selectedKey
            val interaction = remember { MutableInteractionSource() }
            val hovered by interaction.collectIsHoveredAsState()
            val ratio = if (bucket.seconds <= 0L) 0.04f else (bucket.seconds.toFloat() / maxSeconds.toFloat()).coerceIn(0.08f, 1f)
            val animatedRatioState = rememberPacedFloatState(
                targetValue = ratio,
                durationMs = 280,
                easing = Tokens.Motion.SectionEasing,
                reduced = reduced,
            )
            val cardBg = Tokens.Color.PanelCard
            val barColorState = rememberPacedColorState(
                targetValue = when {
                    selected -> Tokens.Color.Accent.compositeOver(cardBg)
                    hovered && bucket.seconds > 0L -> Tokens.Color.Accent.copy(alpha = 0.72f).compositeOver(cardBg)
                    bucket.seconds > 0L -> Tokens.Color.Accent.copy(alpha = 0.34f).compositeOver(cardBg)
                    hovered -> Tokens.Color.TextTertiary.copy(alpha = 0.28f).compositeOver(cardBg)
                    else -> Tokens.Color.BorderHairline.compositeOver(cardBg)
                },
                durationMs = 150,
                reduced = reduced,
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
                val widthFraction = if (buckets.size > 8) 0.72f else 0.54f
                Canvas(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    val delayFrac = (idx * 0.025f).coerceAtMost(0.32f)
                    val barReveal = if (reduced) {
                        1f
                    } else {
                        ((revealAnim.value - delayFrac) / (1f - delayFrac)).coerceIn(0f, 1f)
                    }
                    val barW = size.width * widthFraction
                    val barH = (size.height * animatedRatioState.value * barReveal).coerceAtLeast(0f)
                    if (barH > 0f) {
                        val left = (size.width - barW) / 2f
                        val r = minOf(8.dp.toPx(), barW / 2f, barH / 2f)
                        drawRoundRect(
                            color = barColorState.value,
                            topLeft = Offset(left, size.height - barH),
                            size = Size(barW, barH),
                            cornerRadius = CornerRadius(r, r),
                        )
                    }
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
    modifier: Modifier = Modifier,
) {
    val reduced = LocalReduceMotion.current
    val firstDay = anchorDate.withDayOfMonth(1)
    val leadingBlanks = (firstDay.dayOfWeek.value - 1).coerceIn(0, 6)
    val maxSeconds = remember(buckets) { buckets.maxOfOrNull { it.seconds }?.coerceAtLeast(1L) ?: 1L }
    val activeDays = remember(buckets) { buckets.count { it.seconds > 0L } }
    val cells: List<StatsChartBucket?> = List(leadingBlanks) { null } + buckets
    val rows = cells.chunked(7)
    val heatmapReveal = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(anchorDate.year, anchorDate.monthValue, reduced) {
        if (reduced) {
            heatmapReveal.snapTo(1f)
        } else {
            heatmapReveal.snapTo(0f)
            heatmapReveal.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = 360,
                    easing = Tokens.Motion.SectionEasing,
                ),
            )
        }
    }

    Column(
        modifier = modifier.graphicsLayer {
            val p = heatmapReveal.value.coerceIn(0f, 1f)
            alpha = p
            if (!reduced) {
                translationY = 6.dp.toPx() * (1f - p)
            }
        },
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf("一", "二", "三", "四", "五", "六", "日").forEach { wd ->
                    MixText(
                        text = wd,
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.sp,
                        style = Tokens.Type.Micro.copy(weight = FontWeight.Medium)
                            .toTextStyle().copy(textAlign = TextAlign.Center),
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            rows.forEach { weekRow ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (col in 0 until 7) {
                        val bucket = weekRow.getOrNull(col)
                        if (bucket == null) {
                            Spacer(Modifier.weight(1f).height(44.dp))
                        } else {
                            val selected = bucket.key == selectedKey
                            val intensity = if (bucket.seconds <= 0L) 0f else (bucket.seconds.toFloat() / maxSeconds.toFloat()).coerceIn(0.15f, 1f)
                            val interaction = remember(bucket.key) { MutableInteractionSource() }
                            val hovered by interaction.collectIsHoveredAsState()
                            val cardBg = Tokens.Color.PanelCard
                            val targetBg = when {
                                selected -> Tokens.Color.Accent.compositeOver(cardBg)
                                bucket.seconds <= 0L && hovered -> Tokens.Color.BgSunken.compositeOver(cardBg)
                                bucket.seconds <= 0L -> Tokens.Color.BgSunken.copy(alpha = 0.52f).compositeOver(cardBg)
                                intensity < 0.35f -> Tokens.Color.Accent.copy(alpha = if (hovered) 0.28f else 0.18f).compositeOver(cardBg)
                                intensity < 0.70f -> Tokens.Color.Accent.copy(alpha = if (hovered) 0.56f else 0.44f).compositeOver(cardBg)
                                else -> Tokens.Color.Accent.copy(alpha = if (hovered) 0.88f else 0.78f).compositeOver(cardBg)
                            }
                            val cellBgState = rememberPacedColorState(
                                targetValue = targetBg,
                                durationMs = 150,
                                reduced = reduced,
                            )
                            val textColor = when {
                                selected || intensity >= 0.70f -> Tokens.Color.OnAccent
                                bucket.isToday -> Tokens.Color.AccentText
                                bucket.seconds > 0L -> Tokens.Color.TextPrimary
                                else -> Tokens.Color.TextSecondary
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .drawBehind { drawRect(cellBgState.value) }
                                    .pointerHoverIcon(PointerIcon.Hand)
                                    .hoverable(interaction)
                                    .clickable(interactionSource = interaction, indication = null) { onSelectBucket(bucket.key) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    MixText(
                                        text = bucket.shortLabel,
                                        color = textColor,
                                        fontSize = 12.sp,
                                        style = Tokens.Type.Micro.copy(
                                            size = 12.sp,
                                            weight = if (selected || bucket.isToday) FontWeight.SemiBold else FontWeight.Medium,
                                        ).toTextStyle().copy(fontFeatureSettings = "tnum"),
                                    )
                                    if (bucket.seconds > 0L) {
                                        MixText(
                                            text = formatReadingDurationCompact(bucket.seconds),
                                            color = textColor.copy(alpha = if (selected || intensity >= 0.70f) 0.90f else 0.78f),
                                            fontSize = 9.5.sp,
                                            style = Tokens.Type.Micro.copy(size = 9.5.sp).toTextStyle()
                                                .copy(fontFeatureSettings = "tnum"),
                                            maxLines = 1,
                                        )
                                    } else if (bucket.isToday) {
                                        Box(
                                            Modifier
                                                .size(4.dp)
                                                .clip(CircleShape)
                                                .background(if (selected) Tokens.Color.OnAccent else Tokens.Color.Accent),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            MixText(
                text = "本月活跃 $activeDays 天",
                color = Tokens.Color.TextTertiary,
                fontSize = 11.sp,
                style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MixText(
                    text = "少",
                    color = Tokens.Color.TextTertiary,
                    fontSize = 10.sp,
                    style = Tokens.Type.Micro.copy(size = 10.sp).toTextStyle(),
                )
                listOf(
                    Tokens.Color.BgSunken.copy(alpha = 0.65f),
                    Tokens.Color.Accent.copy(alpha = 0.18f),
                    Tokens.Color.Accent.copy(alpha = 0.44f),
                    Tokens.Color.Accent.copy(alpha = 0.78f),
                ).forEach { swatch ->
                    Box(
                        Modifier
                            .size(10.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(swatch),
                    )
                }
                MixText(
                    text = "多",
                    color = Tokens.Color.TextTertiary,
                    fontSize = 10.sp,
                    style = Tokens.Type.Micro.copy(size = 10.sp).toTextStyle(),
                )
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
    stretchEmpty: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Tokens.Color.BgElevatedSolid)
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
                modifier = if (stretchEmpty) {
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .heightIn(min = 148.dp)
                } else {
                    Modifier
                        .fillMaxWidth()
                        .height(148.dp)
                },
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
        val sourceId = remember(item.source) {
            SourceId.parse(item.source) ?: SourceId.UNKNOWN
        }
        var localCover by remember(item.coverUrl) {
            mutableStateOf(CoverCache.peekLocalUri(item.coverUrl))
        }
        LaunchedEffect(item.coverUrl, sourceId) {
            if (localCover == null && !item.coverUrl.isNullOrBlank()) {
                localCover = CoverCache.resolve(item.coverUrl, sourceId)
            }
        }
        val displayCover = localCover ?: item.coverUrl?.takeIf { CoverCache.canFallbackToRawUri(it, sourceId) }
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
                    mediaAccess = CoverCache.mediaAccessFor(displayCover, sourceId),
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

        if (item.existsInDb || (!sourceId.isLocal && SourceRegistry.isKnownAndInstalled(sourceId))) {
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
    val reduced = LocalReduceMotion.current
    val maxSeconds = remember(items) { items.maxOfOrNull { it.seconds }?.coerceAtLeast(1L) ?: 1L }
    // CONSTRAINT: 排行榜进度条共用单个 Animatable 在 Canvas 绘制阶段从左向右生长，零组合重组。
    val barRevealAnim = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(periodTitle, items.firstOrNull()?.mangaId, items.size, reduced) {
        if (reduced) {
            barRevealAnim.snapTo(1f)
        } else {
            barRevealAnim.snapTo(0f)
            barRevealAnim.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = 480,
                    easing = Tokens.Motion.SectionEasing,
                ),
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Tokens.Color.BgElevatedSolid)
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
                        val sourceId = remember(item.source) {
                            SourceId.parse(item.source) ?: SourceId.UNKNOWN
                        }
                        var localCover by remember(item.coverUrl) {
                            mutableStateOf(CoverCache.peekLocalUri(item.coverUrl))
                        }
                        LaunchedEffect(item.coverUrl, sourceId) {
                            if (localCover == null && !item.coverUrl.isNullOrBlank()) {
                                localCover = CoverCache.resolve(item.coverUrl, sourceId)
                            }
                        }
                        val displayCover = localCover ?: item.coverUrl?.takeIf { CoverCache.canFallbackToRawUri(it, sourceId) }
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
                                    mediaAccess = CoverCache.mediaAccessFor(displayCover, sourceId),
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
                            val trackColor = Tokens.Color.BorderHairline
                            val fillColor = Tokens.Color.Accent.copy(alpha = if (rank <= 3) 0.85f else 0.45f)
                            Canvas(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp),
                            ) {
                                val radius = CornerRadius(size.height / 2f, size.height / 2f)
                                drawRoundRect(color = trackColor, cornerRadius = radius)
                                val delayFrac = (idx * 0.04f).coerceAtMost(0.32f)
                                val rowReveal = if (reduced) {
                                    1f
                                } else {
                                    ((barRevealAnim.value - delayFrac) / (1f - delayFrac)).coerceIn(0f, 1f)
                                }
                                val fillW = size.width * ratio * rowReveal
                                if (fillW > 0f) {
                                    drawRoundRect(
                                        color = fillColor,
                                        size = Size(fillW, size.height),
                                        cornerRadius = radius,
                                    )
                                }
                            }
                        }

                        if (item.existsInDb || (!sourceId.isLocal && SourceRegistry.isKnownAndInstalled(sourceId))) {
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
