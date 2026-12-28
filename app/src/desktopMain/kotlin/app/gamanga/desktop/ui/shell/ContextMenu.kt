package app.gamanga.desktop.ui.shell

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softDropShadow

/**
 * 页面级右键菜单的共用件（抽取）。
 *
 * ## 为什么要抽
 *
 * 书架页先写了 [MenuItemRow] 与「按窗口绝对坐标定位的 Popup」这套，浏览历史的右键菜单
 * 需要一模一样的东西。复制一份就会像当初两套搜索框那样慢慢飘（ * 「他们本身是同一个组件」）。所以这里是**唯一实现**，书架页也改成调它。
 *
 * ## 为什么按「窗口坐标」定位而不是按锚点元素
 *
 * 每张卡各持一个 Popup 会在滚动时残留（书架页踩过）。现在菜单只有一个、挂在页面层，
 * 卡片只上报「按下的窗口坐标」，菜单直接落在那儿。
 */
@Composable
internal fun WindowMenu(
    /** 菜单左上角落点（窗口绝对坐标）。 */
    position: Offset,
    onDismiss: () -> Unit,
    width: Dp = 184.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val layoutDirection = LocalLayoutDirection.current
    val point = IntOffset(position.x.toInt(), position.y.toInt())
    val provider = remember(point, layoutDirection) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset = IntOffset(
                point.x.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)),
                point.y.coerceIn(0, (windowSize.height - popupContentSize.height).coerceAtLeast(0)),
            )
        }
    }
    val reduced = LocalReduceMotion.current
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val enterProgress = rememberPacedFloatState(
        targetValue = if (entered) 1f else 0f,
        durationMs = if (reduced) Tokens.Motion.PopoverEnterReducedMs else Tokens.Motion.PopoverEnterMs,
        easing = FastOutSlowInEasing,
        reduced = false,
    )
    Popup(
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
        popupPositionProvider = provider,
    ) {
        Column(
            Modifier
                .graphicsLayer {
                    val p = enterProgress.value
                    alpha = p
                    val base = Tokens.Motion.PopoverInitialScale
                    val s = if (reduced) 1f else base + (1f - base) * p
                    scaleX = s
                    scaleY = s
                }
                .softDropShadow(elevation = 24.dp, cornerRadius = 12.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Tokens.Color.BgElevatedSolid)
                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(12.dp))
                .padding(6.dp)
                .width(width),
            content = content,
        )
    }
}

/** 菜单分隔线。 */
@Composable
internal fun MenuSeparator() {
    Spacer(
        Modifier
            .padding(vertical = 5.dp, horizontal = 6.dp)
            .fillMaxWidth()
            .height(1.dp)
            .background(Tokens.Color.BorderHairline)
    )
}

/** 菜单项：34dp 高、hover 浅灰底，危险项红字 + 浅红底。 */
@Composable
internal fun MenuItemRow(
    label: String,
    icon: ImageVector,
    danger: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val bgState = rememberPacedColorState(
        targetValue = when {
            hovered && danger -> Tokens.Color.DangerSoft
            hovered -> Tokens.Color.BgSunken
            danger -> Tokens.Color.DangerSoft.copy(alpha = 0f)
            else -> Tokens.Color.BgSunken.copy(alpha = 0f)
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Row(
        Modifier
            .fillMaxWidth()
            .height(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (danger) Tokens.Color.Danger else Tokens.Color.TextTertiary,
            modifier = Modifier.size(16.dp),
        )
        MixText(
            text = label,
            color = if (danger) Tokens.Color.Danger else Tokens.Color.TextPrimary,
            fontSize = Tokens.Type.Body.size,
            style = Tokens.Type.Body.toTextStyle(),
        )
    }
}
