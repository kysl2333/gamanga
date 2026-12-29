package app.gamanga.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import app.gamanga.desktop.ui.theme.popoverEnterMotion
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.softDropShadow

/** 标准下拉选项条目。 */
internal data class AppDropdownOption(
    val label: String,
    val selected: Boolean,
    val onSelect: () -> Unit,
)

/**
 * 全应用统一标准的紧凑下拉选择器：
 * - 触发按钮采用纯白不透明圆角胶囊（8dp 圆角 + 细描边 + 悬停中性灰过渡）；
 * - 弹出面板采用纯白不透明圆角卡片（12dp 圆角 + 柔和阴影 + 1px 描边），无半透明与锐角；
 * - 内部选项行采用 8dp 圆角高亮，选中态使用主蓝文字 + 柔和蓝底 + 右侧勾选标记。
 */
@Composable
internal fun AppCompactDropdown(
    selectedLabel: String,
    options: List<AppDropdownOption>,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    maxTriggerWidth: Dp = 160.dp,
    triggerFontSize: TextUnit = 12.sp,
    triggerHorizontalPadding: Dp = 10.dp,
    triggerVerticalPadding: Dp = 5.dp,
    showBorder: Boolean = true,
    triggerBackgroundColor: Color? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    val triggerInteraction = remember { MutableInteractionSource() }
    val triggerHovered by triggerInteraction.collectIsHoveredAsState()
    val triggerPressed by triggerInteraction.collectIsPressedAsState()
    val triggerShape = RoundedCornerShape(8.dp)
    val menuShape = RoundedCornerShape(12.dp)
    val density = LocalDensity.current
    val reduceMotion = LocalReduceMotion.current
    val baseTriggerBg = triggerBackgroundColor ?: Tokens.Color.BgElevatedSolid

    val triggerBgState = rememberPacedColorState(
        targetValue = when {
            !enabled -> Tokens.Color.BgSunken
            triggerPressed -> Tokens.Color.BgSunken
            expanded -> baseTriggerBg
            triggerHovered -> Tokens.Color.HoverNeutral.compositeOver(baseTriggerBg)
            else -> baseTriggerBg
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduceMotion,
    )
    val triggerBorderState = rememberPacedColorState(
        targetValue = when {
            expanded -> Tokens.Color.Indicator.copy(alpha = 0.55f)
            else -> Tokens.Color.BorderHairline
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduceMotion,
    )

    Box(modifier) {
        Row(
            Modifier
                .clip(triggerShape)
                .drawWithCache {
                    val sw = 1.dp.toPx()
                    val half = sw * 0.5f
                    val r = 8.dp.toPx()
                    val stroke = Stroke(width = sw)
                    onDrawBehind {
                        drawRect(triggerBgState.value)
                        if (showBorder) {
                            drawRoundRect(
                                color = triggerBorderState.value,
                                topLeft = Offset(half, half),
                                size = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f)),
                                cornerRadius = CornerRadius(r, r),
                                style = stroke,
                            )
                        }
                    }
                }
                .hoverable(triggerInteraction, enabled = enabled)
                .clickable(
                    interactionSource = triggerInteraction,
                    indication = null,
                    enabled = enabled,
                ) { expanded = !expanded }
                .padding(horizontal = triggerHorizontalPadding, vertical = triggerVerticalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            MixText(
                selectedLabel,
                color = if (enabled) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
                fontSize = triggerFontSize,
                style = TextStyle(fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = maxTriggerWidth),
            )
            MixText(
                if (expanded) "▴" else "▾",
                color = if (expanded) Tokens.Color.AccentText else Tokens.Color.TextSecondary,
                fontSize = 10.sp,
            )
        }

        if (expanded) {
            val menuReduced = LocalReduceMotion.current
            val yOffsetPx = with(density) { 34.dp.roundToPx() }
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, yOffsetPx),
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true),
            ) {
                Column(
                    Modifier
                        .popoverEnterMotion(
                            reduced = menuReduced,
                            transformOrigin = TransformOrigin(0.5f, 0f),
                            offsetYDp = -4f,
                        )
                        .width(IntrinsicSize.Max)
                        .widthIn(min = 128.dp, max = 320.dp)
                        .softDropShadow(
                            elevation = 12.dp,
                            cornerRadius = 10.dp,
                            color = Color(0x28000000),
                        )
                        .clip(menuShape)
                        .background(Tokens.Color.BgElevatedSolid)
                        .border(1.dp, Tokens.Color.BorderHairline, menuShape)
                        .padding(5.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    options.forEach { opt ->
                        AppDropdownOptionRow(
                            option = opt,
                            onDismiss = { expanded = false },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppDropdownOptionRow(
    option: AppDropdownOption,
    onDismiss: () -> Unit,
) {
    val rowInteraction = remember { MutableInteractionSource() }
    val rowHovered by rowInteraction.collectIsHoveredAsState()
    val rowPressed by rowInteraction.collectIsPressedAsState()
    val reduceMotion = LocalReduceMotion.current
    val itemShape = RoundedCornerShape(8.dp)
    val rowBgState = rememberPacedColorState(
        targetValue = when {
            option.selected -> Tokens.Color.AccentSoft
            rowPressed -> Tokens.Color.BgSunken
            rowHovered -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        durationMs = 100,
        reduced = reduceMotion,
    )

    Row(
        Modifier
            .fillMaxWidth()
            .clip(itemShape)
            .drawBehind { drawRect(rowBgState.value) }
            .hoverable(rowInteraction)
            .clickable(
                interactionSource = rowInteraction,
                indication = null,
            ) {
                onDismiss()
                option.onSelect()
            }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MixText(
            option.label,
            color = if (option.selected) Tokens.Color.AccentText else Tokens.Color.TextPrimary,
            fontSize = 12.sp,
            style = TextStyle(
                fontWeight = if (option.selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (option.selected) {
            Spacer(Modifier.width(4.dp))
            MixText(
                "✓",
                color = Tokens.Color.AccentText,
                fontSize = 11.5.sp,
                style = TextStyle(fontWeight = FontWeight.SemiBold),
            )
        }
    }
}
