package app.gamanga.desktop.ui.library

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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.gamanga.desktop.data.cleanTagName
import app.gamanga.desktop.data.normalizeTagKey
import app.gamanga.desktop.model.MangaTag
import app.gamanga.desktop.source.BangumiClient
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.popoverEnterMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.pressScale
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.softDropShadow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 详情页统一纯净标签栏（纯图标编辑按钮 + Tooltip）。 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun DetailTagBar(
    tags: List<MangaTag>,
    bangumiSubjectId: Int?,
    onEdit: () -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        tags.forEach { tag ->
            Box(
                Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.PanelCard)
                    .padding(horizontal = 9.dp, vertical = 3.dp),
            ) {
                MixText(
                    text = tag.name,
                    style = Tokens.Type.Caption.toTextStyle(),
                    color = Tokens.Color.TextSecondary,
                    maxLines = 1,
                )
            }
        }
        if (bangumiSubjectId != null) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.PanelCard)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                MixText(
                    text = "BGM #$bangumiSubjectId",
                    style = Tokens.Type.Caption.toTextStyle().copy(fontSize = 11.sp),
                    color = Tokens.Color.TextTertiary,
                    maxLines = 1,
                )
            }
        }
        val editLabel = if (tags.isEmpty()) "添加标签" else "编辑标签"
        val interaction = remember { MutableInteractionSource() }
        val hovered by interaction.collectIsHoveredAsState()
        val reduced = LocalReduceMotion.current
        val iconBgState = rememberPacedColorState(
            targetValue = if (hovered) Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.PanelCard) else Tokens.Color.PanelCard,
            durationMs = Tokens.Motion.HoverMs,
            reduced = reduced,
        )
        TooltipArea(
            tooltip = { OrgTooltipBubble(editLabel) },
            delayMillis = 350,
            tooltipPlacement = TooltipPlacement.CursorPoint(offset = DpOffset(0.dp, 20.dp)),
        ) {
            Box(
                Modifier
                    .size(24.dp)
                    .pressScale(interaction, reduced)
                    .clip(CircleShape)
                    .drawBehind { drawRect(iconBgState.value) }
                    .hoverable(interaction)
                    .clickable(interactionSource = interaction, indication = null, onClick = onEdit),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DockIcons.Tag,
                    contentDescription = editLabel,
                    tint = if (hovered) Tokens.Color.AccentText else Tokens.Color.TextSecondary,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}

/** 编辑标签 + Bangumi 匹配弹窗（支持热度排序标签导入）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TagEditorDialog(
    mangaTitle: String,
    allTags: List<MangaTag>,
    initialTagIds: Set<String>,
    initialBangumiId: Int?,
    onDismiss: () -> Unit,
    onSaveTags: (selectedIds: Set<String>, newTagNames: List<String>, bangumiSubjectId: Int?) -> Unit,
) {
    var selectedIds by remember(initialTagIds) { mutableStateOf(initialTagIds) }
    var pendingNewNames by remember { mutableStateOf<List<String>>(emptyList()) }
    var newTagInput by remember { mutableStateOf("") }
    var matchedBangumiId by remember(initialBangumiId) { mutableStateOf(initialBangumiId) }

    var bgmQuery by remember(mangaTitle) { mutableStateOf(BangumiClient.searchTitle(mangaTitle)) }
    var bgmLoading by remember { mutableStateOf(false) }
    var bgmError by remember { mutableStateOf<String?>(null) }
    var bgmResults by remember { mutableStateOf<List<BangumiClient.Item>>(emptyList()) }
    var bgmPicked by remember { mutableStateOf<BangumiClient.Item?>(null) }
    var bgmSearchJob by remember { mutableStateOf<Job?>(null) }
    var bgmSearchGen by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()

    fun commitNewTagInput() {
        val parts = newTagInput.split(',', '，', ';', '；').mapNotNull(::cleanTagName)
        if (parts.isEmpty()) return
        val nextIds = selectedIds.toMutableSet()
        val nextNew = pendingNewNames.toMutableList()
        parts.forEach { cleaned ->
            val key = normalizeTagKey(cleaned)
            val existing = allTags.firstOrNull { it.normalizedName == key }
            if (existing != null) nextIds.add(existing.id)
            else if (nextNew.none { normalizeTagKey(it) == key }) nextNew.add(cleaned)
        }
        selectedIds = nextIds
        pendingNewNames = nextNew
        newTagInput = ""
    }

    fun importBgmTag(raw: String) {
        val cleaned = cleanTagName(raw) ?: return
        val key = normalizeTagKey(cleaned)
        val existing = allTags.firstOrNull { it.normalizedName == key }
        if (existing != null) {
            selectedIds = selectedIds + existing.id
        } else if (pendingNewNames.none { normalizeTagKey(it) == key }) {
            pendingNewNames = pendingNewNames + cleaned
        }
    }

    fun searchBgm() {
        val kw = bgmQuery.trim()
        if (kw.isEmpty()) return
        bgmSearchJob?.cancel()
        val gen = ++bgmSearchGen
        bgmLoading = true
        bgmError = null
        bgmPicked = null
        bgmSearchJob = scope.launch {
            try {
                val found = BangumiClient.search(keyword = kw, sort = "match").items.take(8)
                if (gen != bgmSearchGen) return@launch
                bgmResults = found
                if (found.isEmpty()) bgmError = "未找到匹配的 Bangumi 条目"
            } catch (e: CancellationException) {
                throw e
            } catch (e: BangumiClient.AuthException) {
                if (gen == bgmSearchGen) bgmError = e.message
            } catch (e: BangumiClient.NetworkException) {
                if (gen == bgmSearchGen) bgmError = e.message
            } catch (e: Throwable) {
                if (gen == bgmSearchGen) bgmError = "搜索失败：${e.message ?: "请稍后重试"}"
            } finally {
                if (gen == bgmSearchGen) bgmLoading = false
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val shape = RoundedCornerShape(Tokens.Radius.Card)
        Column(
            Modifier
                .width(560.dp)
                .heightIn(max = 640.dp)
                .popoverEnterMotion(reduced = LocalReduceMotion.current, offsetYDp = 8f)
                .softDropShadow(elevation = Tokens.Elevation.Overlay, cornerRadius = Tokens.Radius.Card)
                .clip(shape)
                .background(Tokens.Color.BgElevatedSolid)
                .border(1.dp, Tokens.Color.BorderHairline, shape)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                MixText(
                    text = "编辑标签 · $mangaTitle",
                    style = Tokens.Type.Subtitle.toTextStyle(),
                    color = Tokens.Color.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = DockIcons.Close,
                    contentDescription = "关闭",
                    tint = Tokens.Color.TextTertiary,
                    modifier = Modifier
                        .size(16.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onDismiss,
                        ),
                )
            }

            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val insetBg = dialogInsetSurfaceColor()
                val inputShape = RoundedCornerShape(Tokens.Radius.Control)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(inputShape)
                            .background(insetBg)
                            .border(1.dp, Tokens.Color.BorderHairline, inputShape)
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                    ) {
                        if (newTagInput.isEmpty()) {
                            MixText(
                                text = "输入新标签（逗号分隔或回车添加）",
                                style = Tokens.Type.Caption.toTextStyle(),
                                color = Tokens.Color.TextTertiary,
                            )
                        }
                        BasicTextField(
                            value = newTagInput,
                            onValueChange = { newTagInput = it },
                            singleLine = true,
                            textStyle = Tokens.Type.Body.toTextStyle().copy(color = Tokens.Color.TextPrimary),
                            cursorBrush = SolidColor(Tokens.Color.AccentText),
                            modifier = Modifier
                                .fillMaxWidth()
                                .onPreviewKeyEvent { ev ->
                                    if (ev.type == KeyEventType.KeyDown && ev.key == Key.Enter) {
                                        commitNewTagInput()
                                        true
                                    } else false
                                },
                        )
                    }
                    OrgPillChip(
                        label = "添加",
                        selected = newTagInput.isNotBlank(),
                        accent = true,
                        onClick = ::commitNewTagInput,
                    )
                }

                if (pendingNewNames.isNotEmpty()) {
                    MixText(
                        text = "待新增标签",
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        pendingNewNames.forEach { name ->
                            OrgPillChip(
                                label = name,
                                selected = true,
                                accent = true,
                                onClick = { pendingNewNames = pendingNewNames - name },
                                trailingClose = { pendingNewNames = pendingNewNames - name },
                            )
                        }
                    }
                }

                if (allTags.isNotEmpty()) {
                    MixText(
                        text = "已有标签",
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        allTags.forEach { tag ->
                            val selected = tag.id in selectedIds
                            OrgPillChip(
                                label = tag.name,
                                selected = selected,
                                accent = false,
                                onClick = {
                                    selectedIds = if (selected) selectedIds - tag.id else selectedIds + tag.id
                                },
                            )
                        }
                    }
                }

                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(Tokens.Color.BorderHairline),
                )
                Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(
                            imageVector = DockIcons.Bangumi,
                            contentDescription = null,
                            tint = Tokens.Color.TextSecondary,
                            modifier = Modifier.size(16.dp),
                        )
                        MixText(
                            text = "Bangumi 标签匹配",
                            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                            color = Tokens.Color.TextPrimary,
                        )
                        if (matchedBangumiId != null) {
                            MixText(
                                text = "已绑定 #$matchedBangumiId",
                                style = Tokens.Type.Caption.toTextStyle(),
                                color = Tokens.Color.AccentText,
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(inputShape)
                                .background(insetBg)
                                .border(1.dp, Tokens.Color.BorderHairline, inputShape)
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                        ) {
                            BasicTextField(
                                value = bgmQuery,
                                onValueChange = { bgmQuery = it },
                                singleLine = true,
                                textStyle = Tokens.Type.Caption.toTextStyle().copy(color = Tokens.Color.TextPrimary),
                                cursorBrush = SolidColor(Tokens.Color.AccentText),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        OrgPillChip(
                            label = if (bgmLoading) "搜索中…" else "搜索",
                            selected = !bgmLoading && bgmQuery.isNotBlank(),
                            accent = false,
                            onClick = { if (!bgmLoading) searchBgm() },
                        )
                    }

                    bgmError?.let {
                        MixText(text = it, style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.Danger)
                    }

                    if (bgmPicked != null) {
                        val picked = bgmPicked!!
                        MixText(
                            text = "已选：${picked.title}（点击标签导入）",
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextSecondary,
                        )
                        val displayTags = remember(picked) {
                            if (picked.tagCounts.isNotEmpty()) picked.tagCounts.take(18)
                            else picked.tags.take(18).map { it to 0 }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            displayTags.forEach { (tagName, count) ->
                                val label = if (count > 0) "$tagName · $count" else tagName
                                OrgPillChip(
                                    label = label,
                                    selected = false,
                                    accent = false,
                                    onClick = { importBgmTag(tagName) },
                                )
                            }
                        }
                    } else if (bgmResults.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            bgmResults.forEach { item ->
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(inputShape)
                                        .background(insetBg)
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null,
                                        ) {
                                            bgmPicked = item
                                            matchedBangumiId = item.id
                                        }
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    MixText(
                                        text = item.title,
                                        style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                                        color = Tokens.Color.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    item.score?.let { score ->
                                        MixText(
                                            text = "%.1f".format(score),
                                            style = Tokens.Type.Caption.toTextStyle(),
                                            color = Tokens.Color.AccentText,
                                            modifier = Modifier.widthIn(min = 28.dp),
                                        )
                                    }
                                    MixText(
                                        text = "#${item.id}",
                                        style = Tokens.Type.Caption.toTextStyle(),
                                        color = Tokens.Color.TextTertiary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OrgPillChip(label = "取消", selected = false, accent = false, onClick = onDismiss)
                Spacer(Modifier.width(8.dp))
                OrgPillChip(
                    label = "保存",
                    selected = true,
                    accent = true,
                    onClick = {
                        if (newTagInput.isNotBlank()) commitNewTagInput()
                        onSaveTags(selectedIds, pendingNewNames, matchedBangumiId)
                    },
                )
            }
        }
    }
}
