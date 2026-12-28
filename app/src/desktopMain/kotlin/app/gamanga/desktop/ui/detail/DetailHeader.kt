package app.gamanga.desktop.ui.detail

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import app.gamanga.desktop.ui.theme.softDropShadow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.CoverCache
import java.util.concurrent.atomic.AtomicBoolean
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.isHttpOrHttpsUrl
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.RemoteImage
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.MenuItemRow
import app.gamanga.desktop.ui.shell.TextAction
import app.gamanga.desktop.ui.shell.WindowMenu
import app.gamanga.desktop.ui.theme.MotionPacingClock
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.pressScale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

private val CoverFloatDistance = 6.dp
private const val CoverFloatTilt = 1.2f
private val DetailButtonHeight = 38.dp
private const val FLOAT_TAU_SECONDS = 0.09f
private const val FLOAT_SNAP_EPSILON = 0.004f
private const val FLOAT_MOVE_DEADZONE = 0.012f

/**
 * 封面漂浮的统一时钟平滑驱动。
 *
 * CONSTRAINT: 禁止在每次 PointerEventType.Move 时 launch 新协程或独立 delay 循环，
 * 否则高回报率鼠标会频繁抢占并与章节悬停错拍重绘；挂入全局 [MotionPacingClock] 并在绘制阶段读取 x/y，
 * 实现零重组、与页面其余微动效合拍提交、静止 0% CPU/GPU。
 */
internal class CoverFloatDriver {
    var x by mutableFloatStateOf(0f)
        private set
    var y by mutableFloatStateOf(0f)
        private set

    @Volatile
    private var targetX = 0f
    @Volatile
    private var targetY = 0f
    @Volatile
    private var attachedToClock = false
    @Volatile
    private var uiScope: CoroutineScope? = null
    @Volatile
    private var lastClockNanos = 0L
    private val registered = AtomicBoolean(false)

    private val tickCallback: (Long) -> Boolean = { now ->
        val dt = (now - lastClockNanos) / 1_000_000_000f
        lastClockNanos = now
        if (step(dt)) {
            true
        } else {
            registered.set(false)
            if (attachedToClock && (abs(targetX - x) > FLOAT_SNAP_EPSILON || abs(targetY - y) > FLOAT_SNAP_EPSILON)) {
                registered.compareAndSet(false, true)
            } else {
                false
            }
        }
    }

    fun moveTo(nx: Float, ny: Float) {
        val cx = nx.coerceIn(-1f, 1f)
        val cy = ny.coerceIn(-1f, 1f)
        if (abs(cx - targetX) <= FLOAT_MOVE_DEADZONE && abs(cy - targetY) <= FLOAT_MOVE_DEADZONE) return
        targetX = cx
        targetY = cy
        if (attachedToClock) scheduleTick()
    }

    fun reset() {
        if (targetX == 0f && targetY == 0f && x == 0f && y == 0f) return
        targetX = 0f
        targetY = 0f
        if (attachedToClock) scheduleTick()
    }

    fun snapReset() {
        registered.set(false)
        MotionPacingClock.unregister(this)
        targetX = 0f
        targetY = 0f
        x = 0f
        y = 0f
    }

    internal fun step(dtSeconds: Float): Boolean {
        val dt = dtSeconds.coerceIn(0.001f, 0.064f)
        val alpha = 1f - exp(-dt / FLOAT_TAU_SECONDS)
        val dx = targetX - x
        val dy = targetY - y
        if (abs(dx) <= FLOAT_SNAP_EPSILON && abs(dy) <= FLOAT_SNAP_EPSILON) {
            x = targetX
            y = targetY
            return false
        }
        x += dx * alpha
        y += dy * alpha
        return true
    }

    private fun scheduleTick() {
        val scope = uiScope ?: return
        if (!registered.compareAndSet(false, true)) return
        lastClockNanos = System.nanoTime()
        MotionPacingClock.register(this, scope, tickCallback)
    }

    suspend fun runLoop() {
        uiScope = CoroutineScope(currentCoroutineContext())
        attachedToClock = true
        try {
            if (x != targetX || y != targetY) {
                scheduleTick()
            }
            awaitCancellation()
        } finally {
            attachedToClock = false
            uiScope = null
            registered.set(false)
            MotionPacingClock.unregister(this)
        }
    }
}

@Composable
internal fun DetailBackButton(onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val bgState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.HoverNeutral else Tokens.Color.HoverNeutral.copy(alpha = 0f),
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Box(
        Modifier
            .size(36.dp)
            .pressScale(interaction, reduced)
            .clip(CircleShape)
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = DockIcons.Back,
            contentDescription = "返回",
            tint = if (hovered) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
internal fun DetailCover(
    manga: SourceManga,
    sourceType: SourceId,
    width: Dp,
    floatX: () -> Float,
    floatY: () -> Float,
    reloadKey: Int = 0,
    onSaved: (fileName: String) -> Unit,
    onFailed: (message: String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val fileDialog = LocalFileDialogState.current
    val openCoverPreview = LocalCoverPreview.current
    var coverUri by remember(manga.coverUrl) { mutableStateOf(CoverCache.peekLocalUri(manga.coverUrl)) }
    LaunchedEffect(manga.coverUrl, sourceType) { coverUri = CoverCache.resolve(manga.coverUrl, sourceType) }

    var menuOpen by remember { mutableStateOf(false) }
    var menuAnchor by remember { mutableStateOf(Offset.Zero) }
    var originInWindow by remember { mutableStateOf(IntOffset.Zero) }

    fun writeToTarget(target: java.io.File) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                writeCoverTo(manga.coverUrl, sourceType, target)
            }
            result.fold(
                onSuccess = { onSaved(target.name) },
                onFailure = { onFailed("封面保存失败：${it.message ?: "未知原因"}") },
            )
        }
    }

    fun saveCover() {
        val defaultName = defaultCoverFileName(manga.title)
        val dlg = fileDialog
        if (dlg != null) {
            dlg.open(
                AppFileDialogRequest(
                    mode = AppFileDialogMode.SAVE_FILE,
                    title = "保存封面图片",
                    confirmText = "保存图片",
                    extensions = setOf("jpg", "jpeg", "png", "webp"),
                    defaultFileName = defaultName,
                    scopeKey = "save-cover",
                    onPickFiles = { files -> files.firstOrNull()?.let(::writeToTarget) },
                )
            )
        } else {
            val target = chooseCoverSaveFile(defaultName) ?: return
            writeToTarget(target)
        }
    }

    Column(Modifier.width(width)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(3f / 4f)
                // CONSTRAINT: 必须在 graphicsLayer 绘制阶段读取 floatX/floatY，防止鼠标移动引发整面板重组。
                .graphicsLayer {
                    translationX = CoverFloatDistance.toPx() * floatX()
                    translationY = CoverFloatDistance.toPx() * floatY()
                    rotationZ = CoverFloatTilt * floatX()
                }
                .clip(RoundedCornerShape(Tokens.Radius.Card))
                .pointerHoverIcon(PointerIcon.Hand)
                .onGloballyPositioned { coords ->
                    val o = coords.localToWindow(Offset.Zero)
                    originInWindow = IntOffset(o.x.roundToInt(), o.y.roundToInt())
                }
                .pointerInput(manga.coverUrl, manga.title, coverUri, sourceType, openCoverPreview) {
                    awaitPointerEventScope {
                        while (true) {
                            val e = awaitPointerEvent()
                            if (e.type != PointerEventType.Press) continue
                            when {
                                e.buttons.isSecondaryPressed -> {
                                    val at = e.changes.first().position
                                    menuAnchor = Offset(originInWindow.x + at.x, originInWindow.y + at.y)
                                    menuOpen = true
                                    e.changes.forEach { it.consume() }
                                }
                                e.buttons.isPrimaryPressed -> {
                                    val fallbackCover = manga.coverUrl?.takeIf {
                                        sourceType.isLocal || isHttpOrHttpsUrl(it)
                                    }
                                    val previewUrl = coverUri ?: fallbackCover
                                    if (!previewUrl.isNullOrBlank()) {
                                        openCoverPreview?.invoke(
                                            CoverPreviewRequest(
                                                displayUrl = previewUrl,
                                                rawCoverUrl = manga.coverUrl.orEmpty(),
                                                sourceType = sourceType,
                                                title = manga.title,
                                            )
                                        )
                                        e.changes.forEach { it.consume() }
                                    }
                                }
                            }
                        }
                    }
                }
        ) {
            val fallbackCover = manga.coverUrl?.takeIf {
                sourceType.isLocal || isHttpOrHttpsUrl(it)
            }
            val displayCover = coverUri ?: fallbackCover
            RemoteImage(
                url = displayCover,
                contentDescription = manga.title,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                maxDecodeSide = ImageCache.COVER_MAX_SIDE,
                reloadKey = reloadKey,
                mediaAccess = CoverCache.mediaAccessFor(displayCover, sourceType),
            )
            if (menuOpen) {
                WindowMenu(position = menuAnchor, onDismiss = { menuOpen = false }) {
                    MenuItemRow(
                        label = "保存图片到本地",
                        icon = DockIcons.Picture,
                        danger = false,
                    ) {
                        menuOpen = false
                        saveCover()
                    }
                }
            }
        }
        CoverDropShadow(
            floatX = floatX,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
    }
}

@Composable
private fun CoverDropShadow(floatX: () -> Float, modifier: Modifier = Modifier) {
    val dots = remember {
        val rnd = Random(20261027)
        List(14) {
            val angle = rnd.nextFloat() * 6.2832f
            val dist = sqrt(rnd.nextFloat()) * 0.82f
            Offset(cos(angle) * dist, sin(angle) * dist)
        }
    }
    val ink = Tokens.Color.TextPrimary
    Spacer(
        modifier
            .fillMaxWidth(0.72f)
            .height(10.dp)
            .offset(y = (-3).dp)
            .graphicsLayer {
                translationX = CoverFloatDistance.toPx() * floatX() * 0.4f
            }
            .drawWithCache {
                if (size.width <= 0f || size.height <= 0f) {
                    return@drawWithCache onDrawBehind {}
                }
                val center = Offset(size.width / 2f, size.height / 2f)
                val radius = size.width / 2f
                val radialBrush = Brush.radialGradient(
                    colors = listOf(ink.copy(alpha = 0.11f), Color.Transparent),
                    center = center,
                    radius = radius,
                )
                val dotColor = ink.copy(alpha = 0.045f)
                val scaleY = if (size.width > 0f) size.height / size.width else 1f
                onDrawBehind {
                    scale(scaleX = 1f, scaleY = scaleY, pivot = center) {
                        drawCircle(
                            brush = radialBrush,
                            radius = radius,
                            center = center,
                        )
                    }
                    dots.forEach { d ->
                        drawCircle(
                            color = dotColor,
                            radius = 0.6f,
                            center = Offset(center.x + d.x * radius, center.y + d.y * size.height / 2f),
                        )
                    }
                }
            },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DetailHeaderIconButton(
    icon: ImageVector,
    tooltip: String,
    onClick: () -> Unit,
    iconSize: Dp = 17.dp,
    active: Boolean = false,
    activeTint: Color = Tokens.Color.AccentText,
    hoverTint: Color = Tokens.Color.AccentText,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val pulse = remember { androidx.compose.animation.core.Animatable(1f) }
    var firstRender by remember { mutableStateOf(true) }
    LaunchedEffect(active) {
        if (firstRender) {
            firstRender = false
            return@LaunchedEffect
        }
        if (reduced) {
            pulse.snapTo(1f)
        } else {
            pulse.snapTo(if (active) 1.24f else 0.88f)
            pulse.animateTo(
                targetValue = 1f,
                animationSpec = androidx.compose.animation.core.spring(
                    dampingRatio = androidx.compose.animation.core.Spring.DampingRatioMediumBouncy,
                    stiffness = androidx.compose.animation.core.Spring.StiffnessMedium,
                ),
            )
        }
    }
    // CONSTRAINT: 零透明端必须使用 HoverNeutral.copy(alpha = 0f)，禁止 Color.Transparent，
    // 否则透明黑到浅灰的插值中途会闪现深灰。
    val bgState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.HoverNeutral else Tokens.Color.HoverNeutral.copy(alpha = 0f),
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val tintState = rememberPacedColorState(
        targetValue = when {
            active -> activeTint
            hovered -> hoverTint
            else -> Tokens.Color.TextSecondary
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    TooltipArea(
        tooltip = {
            val tipShape = RoundedCornerShape(Tokens.Radius.Control)
            Box(
                modifier = Modifier
                    .softDropShadow(elevation = 4.dp, cornerRadius = Tokens.Radius.Control)
                    .clip(tipShape)
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(1.dp, Tokens.Color.BorderHairline, tipShape),
            ) {
                Text(
                    text = tooltip,
                    color = Tokens.Color.TextPrimary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        },
        delayMillis = 280,
    ) {
        Box(
            Modifier
                .size(32.dp)
                .pressScale(interaction, reduced)
                .clip(RoundedCornerShape(Tokens.Radius.Control))
                .drawBehind { drawRect(bgState.value) }
                .hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = tooltip,
                tint = tintState.value,
                modifier = Modifier
                    .size(iconSize)
                    .graphicsLayer {
                        val s = pulse.value
                        scaleX = s
                        scaleY = s
                    },
            )
        }
    }
}

@Composable
internal fun DetailActions(
    inShelf: Boolean,
    hasChapters: Boolean,
    loading: Boolean,
    downloadMode: Boolean,
    continueLabel: String,
    isLocal: Boolean = false,
    showDownload: Boolean = !isLocal,
    showMigrate: Boolean = !isLocal,
    onRead: () -> Unit,
    onAdd: () -> Unit,
    onRemove: () -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onMigrate: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Tokens.Space.Sm)) {
        Row(horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Sm)) {
            if (showDownload) {
                DetailButton(
                    text = if (downloadMode) "取消多选" else "下载",
                    primary = false,
                    icon = if (downloadMode) DockIcons.Close else DockIcons.Download,
                    onClick = if (downloadMode) onCancelDownload else onDownload,
                    modifier = Modifier.weight(1f),
                )
            }
            DetailButton(
                text = if (inShelf) "移出书架" else "放入书架",
                primary = false,
                onClick = if (inShelf) onRemove else onAdd,
                modifier = Modifier.weight(1f),
            )
        }
        if (hasChapters) {
            DetailButton(
                text = continueLabel,
                primary = true,
                icon = DockIcons.BookOpen,
                onClick = onRead,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            MixText(
                text = if (loading) "章节加载中…" else "章节列表还没取到",
                style = Tokens.Type.Caption.toTextStyle(),
                color = Tokens.Color.TextTertiary,
                modifier = Modifier.padding(vertical = Tokens.Space.Sm),
            )
        }
        if (showMigrate) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Xs),
            ) {
                TextAction(text = "换源…", onClick = onMigrate)
            }
        }
    }
}

@Composable
private fun DetailButton(
    text: String,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val shape = RoundedCornerShape(Tokens.Radius.Control)
    val containerState = rememberPacedColorState(
        targetValue = when {
            primary -> if (hovered) Tokens.Color.AccentHover else Tokens.Color.Accent
            hovered -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgElevatedSolid)
            else -> Tokens.Color.BgElevatedSolid
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val outlineState = rememberPacedColorState(
        targetValue = if (primary) Tokens.Color.BorderHairline.copy(alpha = 0f) else Tokens.Color.BorderHairline,
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val content = if (primary) Tokens.Color.OnAccent else Tokens.Color.TextPrimary
    Row(
        modifier
            .height(DetailButtonHeight)
            .pressScale(interaction, reduced)
            .clip(shape)
            .drawWithCache {
                val strokeW = 1.dp.toPx()
                val half = strokeW * 0.5f
                val r = Tokens.Radius.Control.toPx()
                val stroke = androidx.compose.ui.graphics.drawscope.Stroke(width = strokeW)
                onDrawBehind {
                    drawRect(containerState.value)
                    val bc = outlineState.value
                    if (bc.alpha > 0.004f) {
                        drawRoundRect(
                            color = bc,
                            topLeft = Offset(half, half),
                            size = androidx.compose.ui.geometry.Size(
                                (size.width - strokeW).coerceAtLeast(0f),
                                (size.height - strokeW).coerceAtLeast(0f),
                            ),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
                            style = stroke,
                        )
                    }
                }
            }
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = Tokens.Space.Lg),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(Tokens.Space.Sm))
        }
        MixText(
            text = text,
            style = Tokens.Type.Body.copy(weight = FontWeight.SemiBold).toTextStyle(),
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun ProgressRail(
    percent: Int,
    chapterLabel: String,
    total: Int,
    readCount: Int,
    downloadedCount: Int,
    compact: Boolean = false,
    isLocal: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val fractionState = rememberPacedFloatState(
        targetValue = (percent / 100f).coerceIn(0f, 1f),
        durationMs = Tokens.Motion.ProgressMs,
    )
    val indicatorColor = Tokens.Color.Indicator
    val tnum = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum")

    Column(modifier) {
        Row(verticalAlignment = Alignment.Bottom) {
            MixText(
                text = "$percent%",
                style = Tokens.Type.Title.toTextStyle().copy(fontFeatureSettings = "tnum"),
                color = Tokens.Color.TextPrimary,
            )
            if (compact) {
                Spacer(Modifier.width(12.dp))
                MixText(
                    text = "$chapterLabel / 共 $total 话",
                    style = tnum,
                    color = Tokens.Color.TextSecondary,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                .background(Tokens.Color.BgSunken)
                .drawBehind {
                    val f = fractionState.value.coerceIn(0f, 1f)
                    if (f > 0f) {
                        drawRect(
                            color = indicatorColor,
                            size = androidx.compose.ui.geometry.Size(size.width * f, size.height),
                        )
                    }
                },
        )
        Spacer(Modifier.height(10.dp))
        if (compact) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                MixText("已读 $readCount 话", style = tnum, color = Tokens.Color.TextSecondary)
                if (!isLocal) {
                    MixText("已下载 $downloadedCount 话", style = tnum, color = Tokens.Color.TextSecondary)
                }
            }
        } else {
            MixText("$chapterLabel / 共 $total 话", style = tnum, color = Tokens.Color.TextSecondary)
            Spacer(Modifier.height(6.dp))
            MixText("已读 $readCount 话", style = tnum, color = Tokens.Color.TextSecondary)
            if (!isLocal) {
                Spacer(Modifier.height(6.dp))
                MixText("已下载 $downloadedCount 话", style = tnum, color = Tokens.Color.TextSecondary)
            }
        }
    }
}
