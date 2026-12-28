package app.gamanga.desktop.ui.shell

import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState

/**
 * 文字动作按钮（「查看全部」/「清除全部」/「删除」/「取消」共用）。
 *
 * ## 为什么抽成共用件
 *
 * 「书架页 查看全部文字按键添加触碰和点击的自然动效」，同一轮还要给
 * 浏览历史的「清除全部」加同一个东西。两处各写一份必然飘（搜索框已经踩过一次），
 * 所以这里是唯一实现。
 *
 * ## 动效（三件事叠起来才「自然」）
 *
 * 1. **触碰**：文字色 160ms 过渡到强调色（危险动作到红色），同时背后浮出一块
 *    同色系的浅底（`accent/soft`），从「一个词」变成「一个按钮」，但不高亮描边、不加阴影；
 * 2. **按下**：整块缩到 **0.94**，90ms 下压（快），松手 220ms 回弹（慢）——
 *    下压快、回弹慢是手感的关键，反过来就是「橡皮泥」；
 * 3. 点击语义用 `clickable`（这是真按钮，不是卡片），所以键盘/无障碍语义天然正确。
 *
 * @param idleColor 静止时的文字色。次要动作传 `TextTertiary`；强调链接（「查看全部」）传 `Accent`。
 */
@Composable
internal fun PageFilter(text: String, selected: Boolean, onClick: () -> Unit) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.Accent
            hovered -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Box(
        Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = Tokens.Space.Md, vertical = Tokens.Space.Sm),
    ) {
        MixText(
            text = text,
            color = when {
                selected -> Tokens.Color.OnAccent
                hovered -> Tokens.Color.TextPrimary
                else -> Tokens.Color.TextSecondary
            },
            fontSize = Tokens.Type.Caption.size,
            style = Tokens.Type.Caption.copy(
                weight = if (selected) FontWeight.Medium else FontWeight.Normal,
            ).toTextStyle(),
        )
    }
}

@Composable
internal fun TextAction(
    text: String,
    onClick: () -> Unit,
    danger: Boolean = false,
    idleColor: Color = Tokens.Color.TextTertiary,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val hoverInk = when {
        danger -> Tokens.Color.Danger
        idleColor == Tokens.Color.AccentText || idleColor == Tokens.Color.Accent -> idleColor
        else -> Tokens.Color.TextPrimary
    }
    val soft = if (danger) Tokens.Color.DangerSoft else Tokens.Color.HoverNeutral
    val colorState = rememberPacedColorState(
        targetValue = when {
            !enabled -> Tokens.Color.TextTertiary
            hovered || pressed -> hoverInk
            else -> idleColor
        },
        durationMs = 160,
        reduced = reduced,
    )
    val bgState = rememberPacedColorState(
        targetValue = if (enabled && (hovered || pressed)) soft else soft.copy(alpha = 0f),
        durationMs = 160,
        reduced = reduced,
    )
    val scaleState = rememberPacedFloatState(
        targetValue = if (enabled && pressed && !reduced) 0.94f else 1f,
        durationMs = if (enabled && pressed) 90 else 220,
        reduced = reduced,
    )
    Box(
        modifier
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
                alpha = if (enabled) 1f else 0.5f
            }
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction, enabled = enabled)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = Tokens.Space.Lg - Tokens.Space.Xs, vertical = Tokens.Space.Sm),
    ) {
        MixText(
            text = text,
            color = colorState.value,
            fontSize = Tokens.Type.Body.size,
            style = Tokens.Type.Body.copy(weight = FontWeight.Medium).toTextStyle(),
        )
    }
}
