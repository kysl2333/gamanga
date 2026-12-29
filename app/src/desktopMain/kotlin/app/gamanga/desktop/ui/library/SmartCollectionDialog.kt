package app.gamanga.desktop.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.gamanga.desktop.data.FavoriteFilter
import app.gamanga.desktop.data.ReadStatusFilter
import app.gamanga.desktop.data.SmartCollectionRule
import app.gamanga.desktop.model.MangaCategory
import app.gamanga.desktop.model.MangaTag
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.popoverEnterMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.softDropShadow

/** 新建/保存智能合集弹窗：支持直接配置阅读状态、收藏状态、分类与标签规则。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SaveSmartCollectionDialog(
    initialRule: SmartCollectionRule,
    categories: List<MangaCategory>,
    tags: List<MangaTag>,
    onDismiss: () -> Unit,
    onSave: (name: String, rule: SmartCollectionRule, pinned: Boolean) -> String?,
) {
    val insetBg = dialogInsetSurfaceColor()
    var draft by remember { mutableStateOf(SmartCollectionDraftState.fromRule(initialRule)) }
    LaunchedEffect(initialRule) {
        draft = draft.resetFromRule(initialRule)
    }
    val builtRule = remember(draft) { draft.toRule() }
    val summary = remember(builtRule) { SmartCollectionDraftState.formatRuleSummary(builtRule) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val shape = RoundedCornerShape(Tokens.Radius.Card)
        Column(
            Modifier
                .width(420.dp)
                .heightIn(max = 580.dp)
                .popoverEnterMotion(reduced = LocalReduceMotion.current, offsetYDp = 8f)
                .softDropShadow(elevation = Tokens.Elevation.Overlay, cornerRadius = Tokens.Radius.Card)
                .clip(shape)
                .background(Tokens.Color.BgElevatedSolid)
                .border(1.dp, Tokens.Color.BorderHairline, shape)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MixText(
                text = "新建智能合集",
                style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                color = Tokens.Color.TextPrimary,
            )
            MixText(
                text = "当前规则：$summary",
                style = Tokens.Type.Caption.toTextStyle(),
                color = Tokens.Color.TextSecondary,
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val inputShape = RoundedCornerShape(Tokens.Radius.Control)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(inputShape)
                        .background(insetBg)
                        .border(
                            1.dp,
                            if (draft.errorText != null) Tokens.Color.Danger else Tokens.Color.BorderHairline,
                            inputShape,
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    if (draft.name.isEmpty()) {
                        MixText(
                            text = "合集名称，例如：待补长篇 / 收藏在读",
                            style = Tokens.Type.Body.toTextStyle(),
                            color = Tokens.Color.TextTertiary,
                        )
                    }
                    BasicTextField(
                        value = draft.name,
                        onValueChange = { draft = draft.withName(it) },
                        singleLine = true,
                        textStyle = Tokens.Type.Body.toTextStyle().copy(color = Tokens.Color.TextPrimary),
                        cursorBrush = SolidColor(Tokens.Color.AccentText),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                draft.errorText?.let { err ->
                    MixText(
                        text = err,
                        style = Tokens.Type.Micro.toTextStyle(),
                        color = Tokens.Color.Danger,
                    )
                }
            }

            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    MixText(
                        text = "阅读状态",
                        style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        color = Tokens.Color.TextTertiary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            ReadStatusFilter.ALL to "不限",
                            ReadStatusFilter.UNREAD to "未读",
                            ReadStatusFilter.READING to "在读",
                            ReadStatusFilter.COMPLETED to "已读完",
                        ).forEach { (value, label) ->
                            OrgPillChip(
                                label = label,
                                selected = draft.readStatus == value,
                                accent = true,
                                unselectedBg = insetBg,
                                onClick = { draft = draft.withReadStatus(value) },
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    MixText(
                        text = "收藏状态",
                        style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        color = Tokens.Color.TextTertiary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            FavoriteFilter.ALL to "不限",
                            FavoriteFilter.ONLY_FAVORITE to "仅收藏",
                            FavoriteFilter.NOT_FAVORITE to "未收藏",
                        ).forEach { (value, label) ->
                            OrgPillChip(
                                label = label,
                                selected = draft.favorite == value,
                                accent = true,
                                unselectedBg = insetBg,
                                onClick = { draft = draft.withFavorite(value) },
                            )
                        }
                    }
                }

                if (categories.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        MixText(
                            text = "所属分类（可选）",
                            style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = FontWeight.Medium),
                            color = Tokens.Color.TextTertiary,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            categories.forEach { cat ->
                                OrgPillChip(
                                    label = cat.name,
                                    selected = cat.id in draft.selectedCategoryIds,
                                    accent = true,
                                    unselectedBg = insetBg,
                                    onClick = { draft = draft.toggleCategory(cat.id) },
                                )
                            }
                        }
                    }
                }

                if (tags.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MixText(
                                text = "包含标签（可选）",
                                style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = FontWeight.Medium),
                                color = Tokens.Color.TextTertiary,
                                modifier = Modifier.weight(1f),
                            )
                            if (draft.selectedTagIds.size >= 2) {
                                TagModeSegmented(
                                    mode = draft.tagMode,
                                    trackBg = insetBg,
                                    reduced = LocalReduceMotion.current,
                                    onToggle = { draft = draft.toggleTagMode() },
                                )
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            tags.forEach { tag ->
                                OrgPillChip(
                                    label = tag.name,
                                    selected = tag.id in draft.selectedTagIds,
                                    accent = true,
                                    unselectedBg = insetBg,
                                    onClick = { draft = draft.toggleTag(tag.id) },
                                )
                            }
                        }
                    }
                }
            }

            val pinInteraction = remember { MutableInteractionSource() }
            val pinHovered by pinInteraction.collectIsHoveredAsState()
            val pinShape = RoundedCornerShape(Tokens.Radius.Control)
            Row(
                Modifier
                    .clip(pinShape)
                    .background(if (pinHovered) Tokens.Color.AccentSoft else Color.Transparent)
                    .hoverable(pinInteraction)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .clickable(
                        interactionSource = pinInteraction,
                        indication = null,
                        role = Role.Checkbox,
                    ) { draft = draft.togglePinned() }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val checkShape = RoundedCornerShape(4.dp)
                Box(
                    Modifier
                        .size(16.dp)
                        .clip(checkShape)
                        .background(if (draft.pinned) Tokens.Color.Accent else insetBg)
                        .then(
                            if (!draft.pinned) {
                                Modifier.border(
                                    1.dp,
                                    if (pinHovered) Tokens.Color.Accent else Tokens.Color.BorderHairline,
                                    checkShape,
                                )
                            } else Modifier,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (draft.pinned) {
                        Icon(
                            imageVector = DockIcons.Check,
                            contentDescription = null,
                            tint = Tokens.Color.OnAccent,
                            modifier = Modifier.size(11.dp),
                        )
                    }
                }
                MixText(
                    text = "固定到筛选栏顶部",
                    style = Tokens.Type.Body.toTextStyle(),
                    color = Tokens.Color.TextPrimary,
                )
            }
            Row(
                Modifier.fillMaxWidth(),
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
                OrgPillChip(
                    label = "保存",
                    selected = draft.name.isNotBlank(),
                    accent = true,
                    unselectedBg = insetBg,
                    onClick = {
                        when (val validation = draft.validateForSave()) {
                            is SmartCollectionDraftValidation.Invalid -> {
                                draft = draft.withError(validation.errorMessage)
                            }
                            is SmartCollectionDraftValidation.Valid -> {
                                draft = draft.withError(
                                    onSave(validation.trimmedName, validation.rule, validation.pinned),
                                )
                            }
                        }
                    },
                )
            }
        }
    }
}
