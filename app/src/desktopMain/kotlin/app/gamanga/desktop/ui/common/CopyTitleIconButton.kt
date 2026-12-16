package app.gamanga.desktop.ui.common

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.pressScale
import kotlinx.coroutines.delay
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

/**
 * 通用复制书名图标按钮（供详情页、搜索卡片与推荐页复用）。
 *
 * 悬停或复制成功时弹出深色气泡提示（「复制书名」/「已复制」），
 * 复制成功后切换为 [Tokens.Color.Success] 实心绿底 + 白色打勾弹簧旋转动效，点击不穿透父卡片。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun CopyTitleIconButton(
    title: String,
    modifier: Modifier = Modifier,
    buttonSize: Dp = 20.dp,
    iconSize: Dp = 12.dp,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    val active = hovered || focused
    val reduced = LocalReduceMotion.current
    var copied by remember(title) { mutableStateOf(false) }
    var activePress by remember { mutableStateOf<PressInteraction.Press?>(null) }
    val density = LocalDensity.current

    DisposableEffect(interaction) {
        onDispose {
            activePress?.let {
                interaction.tryEmit(PressInteraction.Cancel(it))
                activePress = null
            }
        }
    }

    fun copyNow(): Boolean = runCatching {
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(title), null)
        copied = true
        true
    }.getOrDefault(false)

    val checkSwap by animateFloatAsState(
        targetValue = if (copied) 1f else 0f,
        animationSpec = if (reduced) {
            snap()
        } else {
            spring(
                dampingRatio = 0.62f,
                stiffness = Spring.StiffnessMediumLow,
            )
        },
        label = "copyTitleCheckSwap",
    )
    // CONSTRAINT: 零透明端必须使用 HoverNeutral.copy(alpha = 0f)，禁止 Color.Transparent 防闪灰。
    val bgColor by animateColorAsState(
        targetValue = when {
            copied -> Tokens.Color.Success
            active -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "copyTitleBg",
    )
    LaunchedEffect(copied) {
        if (copied) {
            delay(1_400)
            copied = false
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        if (hovered || copied) {
            val bubbleShape = RoundedCornerShape(6.dp)
            val bubbleBg = if (Tokens.Color.IsDark) Tokens.Color.BgSunken else Tokens.Color.TextPrimary
            val bubbleFg = if (Tokens.Color.IsDark) Tokens.Color.TextPrimary else Color.White
            Popup(
                alignment = Alignment.TopCenter,
                offset = IntOffset(0, with(density) { (-(buttonSize.value + 8f)).dp.roundToPx() }),
                properties = PopupProperties(focusable = false),
            ) {
                Box(
                    Modifier
                        .shadow(6.dp, bubbleShape, clip = false)
                        .clip(bubbleShape)
                        .background(bubbleBg)
                        .border(1.dp, Tokens.Color.BorderHairline, bubbleShape)
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                ) {
                    MixText(
                        text = if (copied) "已复制" else "复制书名",
                        color = bubbleFg,
                        fontSize = Tokens.Type.Micro.size,
                        style = Tokens.Type.Micro.toTextStyle(),
                    )
                }
            }
        }
        val buttonShape = RoundedCornerShape(if (copied) 999.dp else 5.dp)
        Box(
            Modifier
                .size(buttonSize)
                .pressScale(interaction, reduced)
                .clip(buttonShape)
                .background(bgColor)
                .then(
                    if (focused && !copied) Modifier.border(1.dp, Tokens.Color.Indicator, buttonShape)
                    else Modifier
                )
                .hoverable(interaction)
                .focusable(interactionSource = interaction)
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.Spacebar)) {
                        copyNow()
                    } else {
                        false
                    }
                }
                .semantics {
                    contentDescription = if (copied) "已复制书名" else "复制书名"
                    onClick { copyNow() }
                }
                .onPointerEvent(PointerEventType.Press) { event ->
                    if (event.buttons.isPrimaryPressed && event.changes.none { it.isConsumed }) {
                        val pos = event.changes.firstOrNull()?.position ?: Offset.Zero
                        activePress?.let { interaction.tryEmit(PressInteraction.Cancel(it)) }
                        val press = PressInteraction.Press(pos)
                        activePress = press
                        interaction.tryEmit(press)
                        event.changes.forEach { it.consume() }
                        copyNow()
                    }
                }
                .onPointerEvent(PointerEventType.Release) {
                    activePress?.let {
                        interaction.tryEmit(PressInteraction.Release(it))
                        activePress = null
                    }
                }
                .onPointerEvent(PointerEventType.Exit) {
                    activePress?.let {
                        interaction.tryEmit(PressInteraction.Cancel(it))
                        activePress = null
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (checkSwap < 0.99f) {
                Icon(
                    imageVector = DockIcons.Copy,
                    contentDescription = null,
                    tint = if (active) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
                    modifier = Modifier
                        .size(iconSize)
                        .graphicsLayer {
                            alpha = (1f - checkSwap).coerceIn(0f, 1f)
                            val s = 1f - 0.35f * checkSwap
                            scaleX = s
                            scaleY = s
                            rotationZ = -70f * checkSwap
                        },
                )
            }
            if (checkSwap > 0.01f) {
                Icon(
                    imageVector = DockIcons.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier
                        .size(iconSize)
                        .graphicsLayer {
                            alpha = checkSwap.coerceIn(0f, 1f)
                            val s = 0.55f + 0.45f * checkSwap
                            scaleX = s
                            scaleY = s
                            rotationZ = 80f * (1f - checkSwap)
                        },
                )
            }
        }
    }
}
