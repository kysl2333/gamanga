package app.gamanga.desktop.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import app.gamanga.desktop.ui.common.AppFileDialogState
import app.gamanga.desktop.ui.search.SuccessCheckBadge
import app.gamanga.desktop.ui.theme.AppFont
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.badgeCircleShadow
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softAnimatedDropShadow
import app.gamanga.desktop.ui.theme.softDropShadow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val SettingsCardShape = RoundedCornerShape(16.dp)

/** 设置页右侧内容统一外框：居中 + 最大宽度 Tokens.Layout.SettingsMaxWidth（840dp）。 */
@Composable
internal fun SettingsContentFrame(
    scroll: ScrollState,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(scroll)
            .padding(horizontal = Tokens.Layout.PagePaddingH)
            .padding(top = Tokens.Layout.PageTopInset, bottom = 110.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = Tokens.Layout.SettingsMaxWidth).fillMaxWidth(), content = content)
    }
}

@Composable
internal fun SettingsPageHeader(
    title: String,
    subtitle: String? = null,
    help: String? = null,
    action: (@Composable () -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth().padding(start = 2.dp, bottom = 2.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MixText(
                title,
                style = Tokens.Type.Title.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                color = Tokens.Color.TextPrimary,
            )
            if (!help.isNullOrBlank()) {
                SettingsHelpTip(help)
            }
            if (action != null) {
                Spacer(Modifier.weight(1f))
                action()
            }
        }
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.height(5.dp))
            MixText(subtitle, color = Tokens.Color.TextSecondary, fontSize = 12.sp)
        }
    }
}

/** 通用 `?` 帮助气泡定位器：优先展开于锚点下方，底边空间不足时自动上翻，水平严格夹紧在窗口内。 */
internal class HelpBubblePopupPositionProvider(
    private val alignEnd: Boolean,
    private val gapPx: Int,
    private val marginPx: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val preferredX = if (alignEnd) {
            anchorBounds.right - popupContentSize.width
        } else {
            anchorBounds.left
        }
        val maxX = (windowSize.width - popupContentSize.width - marginPx).coerceAtLeast(marginPx)
        val x = preferredX.coerceIn(marginPx, maxX)

        val belowY = anchorBounds.bottom + gapPx
        val aboveY = anchorBounds.top - popupContentSize.height - gapPx
        val y = when {
            belowY + popupContentSize.height + marginPx <= windowSize.height -> belowY
            aboveY >= marginPx -> aboveY
            else -> belowY.coerceIn(
                marginPx,
                (windowSize.height - popupContentSize.height - marginPx).coerceAtLeast(marginPx),
            )
        }
        return IntOffset(x, y)
    }
}

/** 标题旁圆形 `?` 帮助气泡：悬停 ~180ms 浮现轻量说明卡，点击可临时固定细看。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SettingsHelpTip(
    text: String,
    modifier: Modifier = Modifier,
    alignEnd: Boolean = false,
    contentDescription: String = "查看说明",
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var pinned by remember(text) { mutableStateOf(false) }
    val density = LocalDensity.current
    val popupPositionProvider = remember(density, alignEnd) {
        HelpBubblePopupPositionProvider(
            alignEnd = alignEnd,
            gapPx = with(density) { 6.dp.roundToPx() },
            marginPx = with(density) { 8.dp.roundToPx() },
        )
    }

    Box(modifier) {
        TooltipArea(
            tooltip = {
                if (!pinned) {
                    SettingsHelpBubble(text, onDismiss = { pinned = false })
                }
            },
            delayMillis = 180,
            tooltipPlacement = if (alignEnd) {
                TooltipPlacement.ComponentRect(
                    anchor = Alignment.BottomEnd,
                    alignment = Alignment.TopEnd,
                    offset = DpOffset(0.dp, 6.dp),
                )
            } else {
                TooltipPlacement.ComponentRect(
                    anchor = Alignment.BottomStart,
                    alignment = Alignment.TopStart,
                    offset = DpOffset(0.dp, 6.dp),
                )
            },
        ) {
            val active = hovered || pinned
            Box(
                Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(if (active) Tokens.Color.AccentSoft else Tokens.Color.BgSunken)
                    .border(
                        width = 1.dp,
                        color = if (active) Tokens.Color.Indicator.copy(alpha = 0.45f) else Tokens.Color.BorderHairline,
                        shape = CircleShape,
                    )
                    .hoverable(interaction)
                    .semantics {
                        this.contentDescription = contentDescription
                    }
                    .primaryPress { pinned = !pinned },
                contentAlignment = Alignment.Center,
            ) {
                MixText(
                    "?",
                    color = if (active) Tokens.Color.AccentText else Tokens.Color.TextTertiary,
                    fontSize = 10.sp,
                    style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }
        if (pinned) {
            Popup(
                popupPositionProvider = popupPositionProvider,
                onDismissRequest = { pinned = false },
                properties = PopupProperties(focusable = false),
            ) {
                SettingsHelpBubble(text, onDismiss = { pinned = false })
            }
        }
    }
}

@Composable
private fun SettingsHelpBubble(
    text: String,
    onDismiss: () -> Unit,
) {
    Box(
        Modifier
            .widthIn(min = 120.dp, max = 300.dp)
            .softDropShadow(elevation = 10.dp, cornerRadius = 10.dp, color = Color(0x20000000))
            .clip(RoundedCornerShape(10.dp))
            .background(Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(10.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            )
            .padding(horizontal = 11.dp, vertical = 8.dp),
    ) {
        MixText(
            text = text,
            color = Tokens.Color.TextSecondary,
            fontSize = 11.5.sp,
            style = Tokens.Type.Caption.toTextStyle().copy(lineHeight = 17.sp),
        )
    }
}

/**
 * 可折叠分层设置卡：
 * - 外层仅展示标题、`?` 帮助、状态圆点、摘要与可选快捷控件（如总开关），未启用模块默认收起；
 * - 命中行级全文搜索时自动展开、滚入视口并短暂高亮边框。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SettingsCollapsibleCard(
    title: String,
    cardKey: String? = null,
    summary: String? = null,
    help: String? = null,
    statusColor: Color? = null,
    defaultExpanded: Boolean = false,
    headerTrailing: (@Composable RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by remember(cardKey) { mutableStateOf(defaultExpanded) }
    var highlighted by remember(cardKey) { mutableStateOf(false) }
    val focus = LocalSettingsFocus.current
    val bringIntoView = remember { BringIntoViewRequester() }

    LaunchedEffect(focus?.nonce) {
        if (focus != null && cardKey != null && focus.cardKey == cardKey) {
            expanded = true
            highlighted = true
            delay(60)
            try {
                bringIntoView.bringIntoView()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
            delay(1500)
            highlighted = false
        }
    }

    val reduced = LocalReduceMotion.current
    val borderColorState = rememberPacedColorState(
        targetValue = if (highlighted) Tokens.Color.Indicator else Tokens.Color.Indicator.copy(alpha = 0f),
        durationMs = 220,
        reduced = reduced,
    )
    val chevronRotationState = rememberPacedFloatState(
        targetValue = if (expanded) 180f else 0f,
        durationMs = Tokens.Motion.ChevronMs,
        easing = Tokens.Motion.FluidEasing,
        reduced = reduced,
    )
    val headerInteraction = remember { MutableInteractionSource() }
    val headerHovered by headerInteraction.collectIsHoveredAsState()
    val headerBgState = rememberPacedColorState(
        targetValue = if (headerHovered) Tokens.Color.HoverCollapsible else Tokens.Color.HoverCollapsible.copy(alpha = 0f),
        durationMs = 120,
        reduced = reduced,
    )

    Column(
        Modifier
            .fillMaxWidth()
            .bringIntoViewRequester(bringIntoView)
            .softDropShadow(elevation = 3.dp, cornerRadius = 16.dp, color = Color(0x12000000))
            .clip(SettingsCardShape)
            .background(Tokens.Color.BgElevatedSolid)
            .drawWithCache {
                val sw = 1.5.dp.toPx()
                val half = sw * 0.5f
                val r = 16.dp.toPx()
                val stroke = Stroke(width = sw)
                onDrawWithContent {
                    drawContent()
                    val bc = borderColorState.value
                    if (bc.alpha > 0.004f) {
                        drawRoundRect(
                            color = bc,
                            topLeft = Offset(half, half),
                            size = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f)),
                            cornerRadius = CornerRadius(r, r),
                            style = stroke,
                        )
                    }
                }
            },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = Tokens.Layout.SettingsRowMinHeight)
                .drawBehind { drawRect(headerBgState.value) }
                .hoverable(headerInteraction)
                .primaryPress { expanded = !expanded }
                .padding(
                    horizontal = Tokens.Layout.SettingsCardPaddingH,
                    vertical = Tokens.Layout.SettingsRowPaddingV,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (statusColor != null) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Spacer(Modifier.width(8.dp))
            }
            Column(Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    MixText(
                        title,
                        color = Tokens.Color.TextPrimary,
                        fontSize = 13.5.sp,
                        style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                    )
                    if (!help.isNullOrBlank()) {
                        SettingsHelpTip(help)
                    }
                }
                if (!summary.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    MixText(summary, color = Tokens.Color.TextTertiary, fontSize = 11.5.sp, maxLines = 1)
                }
            }
            if (headerTrailing != null) {
                Spacer(Modifier.width(12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    content = headerTrailing,
                )
            }
            Spacer(Modifier.width(10.dp))
            val chevronInk = Tokens.Color.TextTertiary
            Spacer(
                Modifier
                    .size(14.dp)
                    .graphicsLayer { rotationZ = chevronRotationState.value }
                    .drawWithCache {
                        val p = Path().apply {
                            moveTo(size.width * 0.22f, size.height * 0.36f)
                            lineTo(size.width * 0.50f, size.height * 0.66f)
                            lineTo(size.width * 0.78f, size.height * 0.36f)
                        }
                        val style = Stroke(
                            width = 1.6.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        )
                        onDrawBehind {
                            drawPath(p, color = chevronInk, style = style)
                        }
                    },
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = Tokens.Motion.fadeOrExpandEnter(reduced),
            exit = Tokens.Motion.fadeOrShrinkExit(reduced),
        ) {
            Column(Modifier.fillMaxWidth()) {
                SettingsDivider()
                content()
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SettingsCard(
    cardKey: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    var highlighted by remember(cardKey) { mutableStateOf(false) }
    val focus = LocalSettingsFocus.current
    val bringIntoView = remember { BringIntoViewRequester() }

    LaunchedEffect(focus?.nonce) {
        if (focus != null && cardKey != null && focus.cardKey == cardKey) {
            highlighted = true
            delay(60)
            try {
                bringIntoView.bringIntoView()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
            delay(1500)
            highlighted = false
        }
    }

    val reduced = LocalReduceMotion.current
    val borderColorState = rememberPacedColorState(
        targetValue = if (highlighted) Tokens.Color.Indicator else Tokens.Color.Indicator.copy(alpha = 0f),
        durationMs = 220,
        reduced = reduced,
    )

    Column(
        Modifier.fillMaxWidth()
            .bringIntoViewRequester(bringIntoView)
            .softDropShadow(elevation = 3.dp, cornerRadius = 16.dp, color = Color(0x12000000))
            .clip(SettingsCardShape)
            .background(Tokens.Color.BgElevatedSolid)
            .drawWithCache {
                val sw = 1.5.dp.toPx()
                val half = sw * 0.5f
                val r = 16.dp.toPx()
                val stroke = Stroke(width = sw)
                onDrawWithContent {
                    drawContent()
                    val bc = borderColorState.value
                    if (bc.alpha > 0.004f) {
                        drawRoundRect(
                            color = bc,
                            topLeft = Offset(half, half),
                            size = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f)),
                            cornerRadius = CornerRadius(r, r),
                            style = stroke,
                        )
                    }
                }
            },
        content = content,
    )
}

@Composable
internal fun SettingsDivider() {
    Box(
        Modifier.fillMaxWidth().padding(horizontal = Tokens.Layout.SettingsCardPaddingH).height(1.dp)
            .background(Tokens.Color.BorderHairline)
    )
}

/** 左标题右控件的一行设置；统一最小行高 64dp 与 20dp 水平留白，单双行分割线节律一致。 */
@Composable
internal fun SettingsRow(
    title: String,
    desc: String? = null,
    help: String? = null,
    trailing: @Composable () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = Tokens.Layout.SettingsRowMinHeight)
            .padding(
                horizontal = Tokens.Layout.SettingsCardPaddingH,
                vertical = Tokens.Layout.SettingsRowPaddingV,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MixText(title, color = Tokens.Color.TextPrimary, fontSize = 13.sp)
                if (!help.isNullOrBlank()) {
                    SettingsHelpTip(help)
                }
            }
            if (!desc.isNullOrBlank()) {
                Spacer(Modifier.height(3.dp))
                MixText(desc, color = Tokens.Color.TextSecondary, fontSize = 11.5.sp)
            }
        }
        Spacer(Modifier.width(20.dp))
        trailing()
    }
}

/** 标题在上、宽控件占满整行的一行设置；可选 [help] 渲染标题旁 `?` 问号气泡。 */
@Composable
internal fun SettingsStackRow(
    title: String,
    desc: String? = null,
    help: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().padding(
            horizontal = Tokens.Layout.SettingsCardPaddingH,
            vertical = Tokens.Layout.SettingsStackRowPaddingV,
        )
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            MixText(title, color = Tokens.Color.TextPrimary, fontSize = 13.sp)
            if (!help.isNullOrBlank()) {
                SettingsHelpTip(help)
            }
        }
        if (!desc.isNullOrBlank()) {
            Spacer(Modifier.height(3.dp))
            MixText(desc, color = Tokens.Color.TextSecondary, fontSize = 11.5.sp)
        }
        Spacer(Modifier.height(9.dp))
        content()
    }
}

@Composable
internal fun SettingsField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    password: Boolean = false,
    passwordToggle: Boolean = false,
    enabled: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    var revealed by remember(password, passwordToggle) { mutableStateOf(false) }
    val shape = RoundedCornerShape(9.dp)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        textStyle = TextStyle(fontSize = 12.5.sp, color = Tokens.Color.TextPrimary, fontFamily = AppFont.Ui),
        visualTransformation = if (password && !revealed) PasswordVisualTransformation() else VisualTransformation.None,
        cursorBrush = SolidColor(Tokens.Color.Indicator),
        interactionSource = interaction,
        modifier = modifier.fillMaxWidth().height(34.dp)
            .clip(shape)
            .background(Tokens.Color.BgBase)
            .border(
                1.dp,
                if (focused) Tokens.Color.Indicator.copy(alpha = .5f) else Tokens.Color.BorderHairline,
                shape,
            )
            .padding(start = 10.dp, end = if (password && passwordToggle) 6.dp else 10.dp),
        decorationBox = { inner ->
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) {
                        MixText(placeholder, color = Tokens.Color.TextTertiary, fontSize = 12.sp, maxLines = 1)
                    }
                    inner()
                }
                if (password && passwordToggle) {
                    val eyeInteraction = remember { MutableInteractionSource() }
                    val eyeHovered by eyeInteraction.collectIsHoveredAsState()
                    Box(
                        Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(if (eyeHovered) Tokens.Color.HoverNeutral else Color.Transparent)
                            .hoverable(eyeInteraction)
                            .clickable(
                                interactionSource = eyeInteraction,
                                indication = null,
                                onClick = { revealed = !revealed },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        PasswordEyeIcon(
                            revealed = revealed,
                            tint = if (eyeHovered || revealed) Tokens.Color.TextSecondary else Tokens.Color.TextTertiary,
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun PasswordEyeIcon(revealed: Boolean, tint: Color) {
    Canvas(Modifier.size(14.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round)
        val eye = Path().apply {
            moveTo(w * 0.1f, h * 0.5f)
            quadraticTo(w * 0.5f, h * 0.12f, w * 0.9f, h * 0.5f)
            quadraticTo(w * 0.5f, h * 0.88f, w * 0.1f, h * 0.5f)
            close()
        }
        drawPath(eye, color = tint, style = stroke)
        drawCircle(color = tint, radius = w * 0.14f, center = Offset(w * 0.5f, h * 0.5f), style = stroke)
        if (!revealed) {
            drawLine(
                color = tint,
                start = Offset(w * 0.18f, h * 0.82f),
                end = Offset(w * 0.82f, h * 0.18f),
                strokeWidth = 1.4.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
internal fun SettingsButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
    danger: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(horizontal = 13.dp),
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var pressed by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) pressed = false }
    val shape = RoundedCornerShape(9.dp)
    val reduced = LocalReduceMotion.current
    val bgState = rememberPacedColorState(
        targetValue = when {
            !enabled -> Tokens.Color.BgSunken
            primary && (hovered || pressed) -> Tokens.Color.AccentHover
            primary -> Tokens.Color.Accent
            pressed -> Tokens.Color.BgSunken
            hovered -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgElevatedSolid)
            else -> Tokens.Color.BgElevatedSolid
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val liftProgressState = rememberPacedFloatState(
        targetValue = if (hovered && !pressed && enabled && !reduced) 1f else 0f,
        durationMs = 140,
        reduced = reduced,
    )
    val contentColor = when {
        !enabled -> Tokens.Color.TextTertiary
        danger -> Tokens.Color.Danger
        primary -> Tokens.Color.OnAccent
        else -> Tokens.Color.TextPrimary
    }
    Row(
        modifier
            .height(32.dp)
            .graphicsLayer {
                scaleX = if (pressed && enabled && !reduced) .97f else 1f
                scaleY = if (pressed && enabled && !reduced) .97f else 1f
            }
            .softAnimatedDropShadow(
                cornerRadius = 9.dp,
                blurRadius = 6.dp,
                restAlpha = 0f,
                hoverAlpha = 0.14f,
                restOffsetY = 0.dp,
                hoverOffsetY = 2.dp,
                restSpread = 0.dp,
                hoverSpread = 0.dp,
                clipInterior = true,
            ) { liftProgressState.value }
            .clip(shape)
            .drawBehind { drawRect(bgState.value) }
            .border(
                1.dp,
                when {
                    primary -> Color.Transparent
                    else -> Tokens.Color.BorderHairline
                },
                shape,
            )
            .hoverable(interaction)
            .primaryPress(
                enabled = enabled,
                onPressedChange = { pressed = it },
                onClick = onClick,
            )
            .padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides contentColor) {
            content()
        }
    }
}

@Composable
internal fun SettingsTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var pressed by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) pressed = false }
    val reduced = LocalReduceMotion.current
    val bgState = rememberPacedColorState(
        targetValue = when {
            !enabled -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
            pressed -> Tokens.Color.BgSunken
            hovered -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val contentColor = if (enabled) Tokens.Color.TextSecondary else Tokens.Color.TextTertiary
    Row(
        modifier.height(32.dp)
            .graphicsLayer {
                scaleX = if (pressed && enabled && !reduced) .97f else 1f
                scaleY = if (pressed && enabled && !reduced) .97f else 1f
            }
            .clip(RoundedCornerShape(9.dp))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .primaryPress(
                enabled = enabled,
                onPressedChange = { pressed = it },
                onClick = onClick,
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides contentColor) {
            content()
        }
    }
}

@Composable
internal fun SettingsSegmented(label: String, selected: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var pressed by remember { mutableStateOf(false) }
    val reduced = LocalReduceMotion.current
    val shape = RoundedCornerShape(8.dp)
    val bgState = rememberPacedColorState(
        targetValue = when {
            selected && (hovered || pressed) -> Tokens.Color.AccentHover
            selected -> Tokens.Color.Accent
            pressed -> Tokens.Color.BgSunken
            hovered -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgElevatedSolid)
            else -> Tokens.Color.BgElevatedSolid
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Box(
        Modifier.height(28.dp)
            .graphicsLayer {
                scaleX = if (pressed && !reduced) .97f else 1f
                scaleY = if (pressed && !reduced) .97f else 1f
            }
            .clip(shape)
            .drawBehind { drawRect(bgState.value) }
            .border(
                1.dp,
                when {
                    selected && Tokens.Color.IsDark -> Color(0x2EFFFFFF)
                    selected -> Color.Transparent
                    else -> Tokens.Color.BorderHairline
                },
                shape,
            )
            .hoverable(interaction)
            .primaryPress(
                onPressedChange = { pressed = it },
                onClick = onClick,
            )
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            label,
            color = when {
                selected -> Tokens.Color.OnAccent
                hovered -> Tokens.Color.TextPrimary
                else -> Tokens.Color.TextSecondary
            },
            fontSize = 11.5.sp,
        )
    }
}

/** 紧凑桌面端开关（40×22dp）：避免 Material 3 Switch 48dp 最小触控框把设置行撑高到 72dp。 */
@Composable
internal fun SettingsSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, enabled: Boolean = true) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    val trackColorState = rememberPacedColorState(
        targetValue = when {
            checked && hovered -> Tokens.Color.Indicator.copy(alpha = 0.88f)
            checked -> Tokens.Color.Indicator
            hovered -> Tokens.Color.SwitchTrackOff.copy(alpha = 0.82f)
            else -> Tokens.Color.SwitchTrackOff
        },
        durationMs = 150,
        reduced = reduced,
    )
    val thumbColorState = rememberPacedColorState(
        targetValue = if (checked) Tokens.Color.SwitchThumbOn else Tokens.Color.SwitchThumbOff,
        durationMs = 150,
        reduced = reduced,
    )
    val thumbProgressState = rememberPacedFloatState(
        targetValue = if (checked) 1f else 0f,
        durationMs = 160,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    Box(
        Modifier
            .size(width = 40.dp, height = 22.dp)
            .graphicsLayer { alpha = if (enabled) 1f else 0.45f }
            .clip(CircleShape)
            .drawBehind { drawRect(trackColorState.value) }
            .then(
                if (focused) Modifier.border(1.5.dp, Tokens.Color.Indicator.copy(alpha = 0.65f), CircleShape)
                else Modifier
            )
            .hoverable(interaction, enabled = enabled)
            .toggleable(
                value = checked,
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(2.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .graphicsLayer { translationX = thumbProgressState.value * 18.dp.toPx() }
                .size(18.dp)
                .badgeCircleShadow()
                .clip(CircleShape)
                .drawBehind { drawRect(thumbColorState.value) },
        )
    }
}

@Composable
internal fun SettingsToast(text: String, error: Boolean) {
    Row(
        Modifier
            .softDropShadow(elevation = 12.dp, cornerRadius = 14.dp, color = Color(0x1F000000))
            .clip(RoundedCornerShape(14.dp))
            .background(Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(14.dp))
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        if (error) {
            Box(
                Modifier.size(18.dp).clip(CircleShape)
                    .background(Tokens.Color.DangerSoft),
                contentAlignment = Alignment.Center,
            ) {
                MixText(
                    "!",
                    color = Tokens.Color.Danger,
                    fontSize = 10.sp,
                )
            }
        } else {
            SuccessCheckBadge(size = 18.dp, iconSize = 11.dp, animationKey = text)
        }
        MixText(text, color = Tokens.Color.TextPrimary, fontSize = 12.5.sp, maxLines = 2)
    }
}

@Composable
internal fun SettingsConfirm(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        val dialogShape = RoundedCornerShape(Tokens.Radius.Dialog)
        Column(
            Modifier
                .widthIn(min = 340.dp, max = 440.dp)
                .softDropShadow(elevation = 24.dp, cornerRadius = Tokens.Radius.Dialog, color = Color(0x28000000))
                .clip(dialogShape)
                .background(Tokens.Color.BgElevatedSolid)
                .border(1.dp, Tokens.Color.BorderHairline, dialogShape)
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MixText(
                title,
                style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                color = Tokens.Color.TextPrimary,
            )
            MixText(
                message,
                color = Tokens.Color.TextSecondary,
                fontSize = 12.5.sp,
                style = Tokens.Type.Body.toTextStyle().copy(lineHeight = 19.sp),
            )
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SettingsTextButton(onClick = onDismiss) {
                    MixText("取消", fontSize = 12.5.sp)
                }
                SettingsButton(onClick = onConfirm, danger = true) {
                    MixText(confirmLabel, fontSize = 12.5.sp)
                }
            }
        }
    }
}

/** 统一异步目录选择：优先使用应用内文件选择器，回退 Swing 选择器时移至后台线程避免阻塞 UI。 */
internal fun pickDirectoryAsync(
    fileDialog: AppFileDialogState?,
    title: String,
    confirmText: String,
    initialDir: File? = null,
    scopeKey: String,
    scope: CoroutineScope,
    onPicked: (File) -> Unit,
) {
    if (fileDialog != null) {
        fileDialog.open(
            AppFileDialogRequest(
                mode = AppFileDialogMode.OPEN_DIRECTORY,
                title = title,
                confirmText = confirmText,
                initialDir = initialDir,
                scopeKey = scopeKey,
                onPickFiles = { files -> files.firstOrNull()?.let(onPicked) },
            )
        )
    } else {
        scope.launch {
            val picked = withContext(Dispatchers.IO) { showDirectoryDialog(title) }
            if (picked != null) onPicked(picked)
        }
    }
}

/** 统一异步文件选择（打开/保存）：优先使用应用内文件选择器，回退 AWT 文件框时移至 IO 线程。 */
internal fun pickFileAsync(
    fileDialog: AppFileDialogState?,
    mode: AppFileDialogMode,
    title: String,
    confirmText: String? = null,
    defaultFileName: String? = null,
    extensions: Set<String> = emptySet(),
    scopeKey: String,
    scope: CoroutineScope,
    acceptFallback: (String) -> Boolean = { name ->
        extensions.isEmpty() || extensions.any { ext -> name.lowercase().endsWith(".${ext.lowercase().trimStart('.')}") }
    },
    onPicked: (File) -> Unit,
) {
    if (fileDialog != null) {
        fileDialog.open(
            AppFileDialogRequest(
                mode = mode,
                title = title,
                confirmText = confirmText ?: if (mode == AppFileDialogMode.SAVE_FILE) "保存" else "选择",
                defaultFileName = defaultFileName,
                extensions = extensions,
                scopeKey = scopeKey,
                onPickFiles = { files -> files.firstOrNull()?.let(onPicked) },
            )
        )
    } else {
        val awtMode = if (mode == AppFileDialogMode.SAVE_FILE) java.awt.FileDialog.SAVE else java.awt.FileDialog.LOAD
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                showFileDialog(awtMode, defaultFileName, acceptFallback)
            }
            if (picked != null) onPicked(picked)
        }
    }
}

// CONSTRAINT: 桌面端 Modifier.clickable 会将右键也视为点击，按钮热区必须仅响应主键且未被内层消费。
@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.primaryPress(
    enabled: Boolean = true,
    onPressedChange: ((Boolean) -> Unit)? = null,
    onClick: () -> Unit,
): Modifier =
    this
        .onPointerEvent(PointerEventType.Press) { event ->
            if (!enabled) return@onPointerEvent
            if (event.buttons.isPrimaryPressed && event.changes.none { it.isConsumed }) {
                event.changes.forEach { it.consume() }
                onPressedChange?.invoke(true)
                try {
                    onClick()
                } finally {
                    // CONSTRAINT: onClick 可能立即弹出模态对话框或失焦导致收不到 Release，复位按下态防按钮卡死缩小。
                    onPressedChange?.invoke(false)
                }
            }
        }
        .onPointerEvent(PointerEventType.Release) {
            onPressedChange?.invoke(false)
        }
        .onPointerEvent(PointerEventType.Exit) {
            onPressedChange?.invoke(false)
        }

internal fun showDirectoryDialog(title: String): File? {
    val previousLaf = runCatching { javax.swing.UIManager.getLookAndFeel() }.getOrNull()
    val owner = java.awt.Frame()
    return try {
        runCatching {
            javax.swing.UIManager.setLookAndFeel(javax.swing.UIManager.getSystemLookAndFeelClassName())
        }
        val chooser = javax.swing.JFileChooser().apply {
            dialogTitle = title
            fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
            isAcceptAllFileFilterUsed = false
        }
        val result = chooser.showOpenDialog(owner)
        if (result == javax.swing.JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
    } catch (_: Exception) {
        null
    } finally {
        owner.dispose()
        runCatching {
            if (previousLaf != null) {
                javax.swing.UIManager.setLookAndFeel(previousLaf)
            } else {
                javax.swing.UIManager.setLookAndFeel(
                    javax.swing.UIManager.getCrossPlatformLookAndFeelClassName()
                )
            }
        }
    }
}

internal fun showFileDialog(
    mode: Int,
    defaultName: String?,
    accept: (String) -> Boolean,
): File? {
    val owner = java.awt.Frame()
    return try {
        val dialog = java.awt.FileDialog(owner, "Gaaa漫画", mode)
        if (defaultName != null) dialog.file = defaultName
        dialog.setFilenameFilter { _, name -> accept(name) }
        dialog.isVisible = true
        val dir = dialog.directory
        val name = dialog.file
        if (dir.isNullOrBlank() || name.isNullOrBlank()) null else File(dir, name)
    } finally {
        owner.dispose()
    }
}
