package app.gamanga.desktop.ui.library

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.gamanga.desktop.data.TagFilterMode
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.pressScale

@Composable
internal fun DrawerInlineAction(
    text: String,
    color: Color,
    hoverBg: Color,
    reduced: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        targetValue = if (hovered) hoverBg else hoverBg.copy(alpha = 0f),
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "drawerInlineActionBg",
    )
    MixText(
        text = text,
        style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = FontWeight.Medium),
        color = if (hovered && color == Tokens.Color.TextSecondary) Tokens.Color.TextPrimary else color,
        modifier = Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .background(bg)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 3.dp),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SmartCollectionRow(
    label: String,
    selected: Boolean,
    selectedBg: Color,
    hoverBg: Color,
    reduced: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val showDelete = selected || hovered
    val bg by animateColorAsState(
        targetValue = when {
            selected -> selectedBg
            hovered -> hoverBg
            else -> hoverBg.copy(alpha = 0f)
        },
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "scRowBg",
    )
    val deleteAlpha by animateFloatAsState(
        targetValue = if (showDelete) 1f else 0f,
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "scRowDelAlpha",
    )
    // CONSTRAINT: 固定 38.dp 高度与常驻 22.dp 删除槽位，避免悬停时整行撑高导致下方标签区抖动。
    Row(
        Modifier
            .fillMaxWidth()
            .height(38.dp)
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .background(bg)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .width(3.dp)
                .height(14.dp)
                .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                .background(
                    if (selected) Tokens.Color.Indicator else Tokens.Color.Indicator.copy(alpha = 0f),
                ),
        )
        MixText(
            text = label,
            style = Tokens.Type.Body.toTextStyle().copy(
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                fontSize = 13.sp,
            ),
            color = if (selected) Tokens.Color.TextPrimary else Tokens.Color.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        val delInteraction = remember { MutableInteractionSource() }
        val delHovered by delInteraction.collectIsHoveredAsState()
        // CONSTRAINT: 保持 TooltipArea 节点常驻以平滑播放 deleteAlpha 淡入淡出，仅在 showDelete 时绘制气泡。
        TooltipArea(
            tooltip = {
                if (showDelete) OrgTooltipBubble("删除合集")
            },
            delayMillis = 400,
            tooltipPlacement = TooltipPlacement.CursorPoint(offset = DpOffset(0.dp, 20.dp)),
        ) {
            Box(
                Modifier
                    .size(22.dp)
                    .graphicsLayer { alpha = deleteAlpha }
                    .clip(CircleShape)
                    .background(if (showDelete && delHovered) hoverBg else hoverBg.copy(alpha = 0f))
                    .hoverable(delInteraction, enabled = showDelete)
                    .clickable(
                        interactionSource = delInteraction,
                        indication = null,
                        enabled = showDelete,
                        onClick = onDelete,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DockIcons.Close,
                    contentDescription = "删除合集",
                    tint = if (delHovered) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
                    modifier = Modifier.size(10.dp),
                )
            }
        }
    }
}

@Composable
internal fun TagModeSegmented(
    mode: TagFilterMode,
    trackBg: Color,
    reduced: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(trackBg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onToggle,
            )
            .padding(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        listOf(TagFilterMode.AND to "且", TagFilterMode.OR to "或").forEach { (m, text) ->
            val active = mode == m
            val bg by animateColorAsState(
                targetValue = if (active) Tokens.Color.Accent else Tokens.Color.Accent.copy(alpha = 0f),
                animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
                label = "tagModeSegBg",
            )
            Box(
                Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(bg)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                MixText(
                    text = text,
                    style = Tokens.Type.Micro.toTextStyle().copy(
                        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                    ),
                    color = if (active) Tokens.Color.OnAccent else Tokens.Color.TextTertiary,
                )
            }
        }
    }
}

@Composable
internal fun DrawerTagChip(
    label: String,
    selected: Boolean,
    unselectedBg: Color,
    hoverBg: Color,
    manageMode: Boolean,
    dragging: Boolean,
    reduced: Boolean,
    onClick: () -> Unit,
    onRequestDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        targetValue = when {
            !manageMode && selected -> Tokens.Color.Accent
            dragging || hovered -> hoverBg
            else -> unselectedBg
        },
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "drawerTagBg",
    )
    val fg = when {
        !manageMode && selected -> Tokens.Color.OnAccent
        dragging || hovered -> Tokens.Color.TextPrimary
        else -> Tokens.Color.TextSecondary
    }
    val capsuleShape = RoundedCornerShape(Tokens.Radius.Capsule)
    Row(
        modifier
            .then(if (!manageMode) Modifier.pressScale(interaction, reduced) else Modifier)
            .then(
                if (dragging) {
                    Modifier.shadow(
                        elevation = Tokens.Elevation.Overlay,
                        shape = capsuleShape,
                        clip = false,
                        ambientColor = Color(0x18000000),
                        spotColor = Color(0x28000000),
                    )
                } else {
                    Modifier
                }
            )
            .clip(capsuleShape)
            .background(bg)
            .then(
                if (dragging) {
                    Modifier.border(1.dp, Tokens.Color.Indicator.copy(alpha = 0.55f), capsuleShape)
                } else {
                    Modifier
                }
            )
            .hoverable(interaction)
            .then(
                if (!manageMode) {
                    Modifier.clickable(
                        interactionSource = interaction,
                        indication = null,
                        onClick = onClick,
                    )
                } else {
                    Modifier
                },
            )
            .padding(
                start = 12.dp,
                end = if (manageMode) 6.dp else 12.dp,
                top = 6.dp,
                bottom = 6.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        MixText(
            text = label,
            style = Tokens.Type.Caption.toTextStyle().copy(
                fontWeight = if (!manageMode && selected) FontWeight.Medium else FontWeight.Normal,
            ),
            color = fg,
            maxLines = 1,
        )
        if (manageMode) {
            val closeInteraction = remember { MutableInteractionSource() }
            val closeHovered by closeInteraction.collectIsHoveredAsState()
            Box(
                Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(if (closeHovered) hoverBg else hoverBg.copy(alpha = 0f))
                    .hoverable(closeInteraction)
                    .clickable(
                        interactionSource = closeInteraction,
                        indication = null,
                        onClick = onRequestDelete,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DockIcons.Close,
                    contentDescription = "删除标签「$label」",
                    tint = if (closeHovered) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
                    modifier = Modifier.size(9.dp),
                )
            }
        }
    }
}

@Composable
internal fun dialogInsetSurfaceColor(): Color =
    if (!Tokens.Color.IsDark && Tokens.Color.PanelCanvas == Tokens.Color.BgBase) {
        Tokens.Color.BgBase
    } else {
        Tokens.Color.BgSunken
    }

@Composable
internal fun DeleteTagConfirmDialog(
    tagName: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val insetBg = dialogInsetSurfaceColor()
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val shape = RoundedCornerShape(Tokens.Radius.Card)
        Column(
            Modifier
                .width(340.dp)
                .shadow(Tokens.Elevation.Overlay, shape)
                .clip(shape)
                .background(Tokens.Color.BgElevatedSolid)
                .border(1.dp, Tokens.Color.BorderHairline, shape)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MixText(
                text = "删除标签",
                style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                color = Tokens.Color.TextPrimary,
            )
            MixText(
                text = "确定删除标签「$tagName」吗？该标签将从所有漫画中移除，此操作无法撤销。",
                style = Tokens.Type.Body.toTextStyle(),
                color = Tokens.Color.TextSecondary,
            )
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OrgPillChip(
                    label = "取消",
                    selected = false,
                    accent = false,
                    unselectedBg = insetBg,
                    onClick = onDismiss,
                )
                Spacer(Modifier.width(8.dp))
                Box(
                    Modifier
                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                        .background(Tokens.Color.Danger)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onConfirm,
                        )
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                ) {
                    MixText(
                        text = "确认删除",
                        style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        color = Color.White,
                    )
                }
            }
        }
    }
}

@Composable
internal fun OrgTooltipBubble(text: String) {
    Surface(
        shape = RoundedCornerShape(Tokens.Radius.Control),
        color = Tokens.Color.BgElevatedSolid,
        shadowElevation = Tokens.Elevation.Card,
    ) {
        MixText(
            text = text,
            style = Tokens.Type.Micro.toTextStyle(),
            color = Tokens.Color.TextPrimary,
            modifier = Modifier
                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Control))
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
internal fun OrgPillChip(
    label: String,
    selected: Boolean,
    accent: Boolean,
    onClick: () -> Unit,
    unselectedBg: Color = Tokens.Color.PanelCard,
    trailingClose: (() -> Unit)? = null,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val hoverBg = if (Tokens.Color.IsDark) {
        Tokens.Color.HoverNeutral
    } else {
        Color.Black.copy(alpha = 0.06f).compositeOver(unselectedBg)
    }
    val bgTarget = when {
        selected && accent -> Tokens.Color.Accent
        selected -> Tokens.Color.AccentHover
        hovered -> hoverBg
        else -> unselectedBg
    }
    val fgTarget = when {
        selected -> Tokens.Color.OnAccent
        hovered -> Tokens.Color.TextPrimary
        else -> Tokens.Color.TextSecondary
    }
    val bg by animateColorAsState(
        targetValue = bgTarget,
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "orgPillBg",
    )
    val fg by animateColorAsState(
        targetValue = fgTarget,
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "orgPillFg",
    )
    Row(
        Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(bg)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        MixText(
            text = label,
            style = Tokens.Type.Caption.toTextStyle().copy(
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            ),
            color = fg,
            maxLines = 1,
        )
        if (trailingClose != null) {
            Icon(
                imageVector = DockIcons.Close,
                contentDescription = "删除合集",
                tint = fg.copy(alpha = 0.85f),
                modifier = Modifier
                    .size(11.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = trailingClose,
                    ),
            )
        }
    }
}
