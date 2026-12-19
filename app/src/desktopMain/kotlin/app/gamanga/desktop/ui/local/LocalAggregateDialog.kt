package app.gamanga.desktop.ui.local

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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.LocalAggregateStore
import app.gamanga.desktop.source.naturalCompare
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens

@Composable
internal fun LocalAggregateDialog(
    initialItems: List<LibraryRepository.LocalLibraryItem>,
    onDismiss: () -> Unit,
    onConfirm: (title: String, orderedMangaIds: List<String>) -> Unit,
) {
    var ordered by remember(initialItems) {
        mutableStateOf(
            initialItems.sortedWith { a, b ->
                naturalCompare(a.shelfItem.entry.title, b.shelfItem.entry.title)
            },
        )
    }
    var titleText by remember(initialItems) {
        mutableStateOf(LocalAggregateStore.suggestAggregateTitle(initialItems.map { it.shelfItem.entry.title }))
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.42f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(540.dp)
                .shadow(
                    elevation = 24.dp,
                    shape = RoundedCornerShape(Tokens.Radius.Dialog),
                    clip = false,
                    ambientColor = Color(0x26000000),
                    spotColor = Color(0x38000000),
                )
                .clip(RoundedCornerShape(Tokens.Radius.Dialog))
                .background(Tokens.Color.PanelCanvas)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            Column(
                Modifier.padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        MixText(
                            text = "聚合为单部漫画",
                            style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                            color = Tokens.Color.TextPrimary,
                        )
                        MixText(
                            text = "仅在应用库层按卷合并目录，不会修改磁盘或远端原始文件，随时可拆分还原",
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextSecondary,
                        )
                    }
                    AggregateIconChip(
                        label = "关闭",
                        icon = DockIcons.Close,
                        onClick = onDismiss,
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    MixText(
                        text = "聚合后书名",
                        style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        color = Tokens.Color.TextSecondary,
                    )
                    BasicTextField(
                        value = titleText,
                        onValueChange = { titleText = it },
                        singleLine = true,
                        textStyle = Tokens.Type.Body.toTextStyle().copy(color = Tokens.Color.TextPrimary),
                        cursorBrush = SolidColor(Tokens.Color.Indicator),
                        decorationBox = { inner ->
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Tokens.Color.PanelCard)
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                            ) {
                                if (titleText.isBlank()) {
                                    MixText(
                                        text = "输入合订本书名",
                                        style = Tokens.Type.Body.toTextStyle(),
                                        color = Tokens.Color.TextTertiary,
                                    )
                                }
                                inner()
                            }
                        },
                    )
                }

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    MixText(
                        text = "卷顺序（共 ${ordered.size} 卷）",
                        style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        color = Tokens.Color.TextSecondary,
                    )
                    AggregateTextButton(
                        text = "按自然序重排",
                        onClick = {
                            ordered = ordered.sortedWith { a, b ->
                                naturalCompare(a.shelfItem.entry.title, b.shelfItem.entry.title)
                            }
                        },
                    )
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 280.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.Card))
                        .background(Tokens.Color.PanelCard)
                        .padding(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    itemsIndexed(ordered, key = { _, item -> item.shelfItem.entry.id }) { idx, item ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Tokens.Color.BgSunken)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Tokens.Color.BgElevatedSolid)
                                    .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                            ) {
                                MixText(
                                    text = "#${idx + 1}",
                                    style = Tokens.Type.Caption.toTextStyle().copy(
                                        fontWeight = FontWeight.SemiBold,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    color = Tokens.Color.TextSecondary,
                                )
                            }
                            Column(Modifier.weight(1f)) {
                                MixText(
                                    text = item.shelfItem.entry.title,
                                    style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                                    color = Tokens.Color.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                MixText(
                                    text = "${item.chapterCount} 话 · ${LocalAggregateStore.extractVolumeLabel(item.shelfItem.entry.title, idx)}",
                                    style = Tokens.Type.Caption.toTextStyle(),
                                    color = Tokens.Color.TextTertiary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            AggregateTextButton(
                                text = "上移",
                                enabled = idx > 0,
                                onClick = {
                                    if (idx > 0) {
                                        val next = ordered.toMutableList()
                                        val moved = next.removeAt(idx)
                                        next.add(idx - 1, moved)
                                        ordered = next
                                    }
                                },
                            )
                            AggregateTextButton(
                                text = "下移",
                                enabled = idx < ordered.lastIndex,
                                onClick = {
                                    if (idx < ordered.lastIndex) {
                                        val next = ordered.toMutableList()
                                        val moved = next.removeAt(idx)
                                        next.add(idx + 1, moved)
                                        ordered = next
                                    }
                                },
                            )
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AggregateActionButton(
                        text = "取消",
                        primary = false,
                        enabled = true,
                        onClick = onDismiss,
                    )
                    Spacer(Modifier.width(10.dp))
                    AggregateActionButton(
                        text = "确认聚合",
                        primary = true,
                        enabled = ordered.size >= 2,
                        onClick = {
                            onConfirm(titleText.trim(), ordered.map { it.shelfItem.entry.id })
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun AggregateIconChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier
            .size(30.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (hovered) Tokens.Color.HoverNeutral else Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(8.dp))
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, tint = Tokens.Color.TextSecondary, modifier = Modifier.size(15.dp))
    }
}

@Composable
private fun AggregateTextButton(
    text: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (enabled && hovered) Tokens.Color.HoverNeutral else Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(6.dp))
            .hoverable(interaction, enabled = enabled)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        MixText(
            text = text,
            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
            color = if (enabled) Tokens.Color.TextSecondary else Tokens.Color.TextTertiary,
        )
    }
}

@Composable
private fun AggregateActionButton(
    text: String,
    primary: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg = when {
        !enabled -> Tokens.Color.BgSunken
        primary && hovered -> Tokens.Color.AccentHover
        primary -> Tokens.Color.Accent
        hovered -> Tokens.Color.HoverNeutral
        else -> Tokens.Color.BgElevatedSolid
    }
    val fg = when {
        !enabled -> Tokens.Color.TextTertiary
        primary -> Tokens.Color.OnAccent
        else -> Tokens.Color.TextPrimary
    }
    Box(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .border(
                1.dp,
                if (primary && enabled) Color.Transparent else Tokens.Color.BorderHairline,
                RoundedCornerShape(10.dp),
            )
            .hoverable(interaction, enabled = enabled)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        MixText(
            text = text,
            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
            color = fg,
        )
    }
}
