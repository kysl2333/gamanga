package app.gamanga.desktop.ui.reader

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.softDropShadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.gamanga.desktop.core.translate.AiGlossaryEntry
import app.gamanga.desktop.core.translate.AiSuggestedName
import app.gamanga.desktop.core.translate.AiTranslateRules
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.popoverEnterMotion
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderGlossaryDialog(
    initialRules: String,
    initialGlossaryInVision: Boolean,
    onDismiss: () -> Unit,
    onSave: (encodedRules: String, glossaryInVision: Boolean) -> Unit,
    suggestedNames: List<AiSuggestedName> = emptyList(),
    onClearSuggestedNames: () -> Unit = {},
) {
    var entries by remember(initialRules) { mutableStateOf(AiTranslateRules.parseGlossaryEntries(initialRules)) }
    var glossaryInVision by remember(initialGlossaryInVision) { mutableStateOf(initialGlossaryInVision) }
    var batchMode by remember { mutableStateOf(false) }
    var editingKey by remember { mutableStateOf<String?>(null) }
    var sourceInput by remember { mutableStateOf(TextFieldValue("")) }
    var targetInput by remember { mutableStateOf(TextFieldValue("")) }
    var batchInput by remember { mutableStateOf(TextFieldValue("")) }
    var limitNotice by remember { mutableStateOf<String?>(null) }
    var copiedNotice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(copiedNotice) {
        if (copiedNotice != null) {
            delay(2000L)
            copiedNotice = null
        }
    }
    val reduced = LocalReduceMotion.current
    val isComposing = sourceInput.composition != null || targetInput.composition != null || batchInput.composition != null

    fun cancelEditing() {
        editingKey = null
        sourceInput = TextFieldValue("")
        targetInput = TextFieldValue("")
    }

    fun startEditing(key: String, entry: AiGlossaryEntry) {
        batchMode = false
        editingKey = key
        sourceInput = TextFieldValue(entry.source)
        targetInput = TextFieldValue(entry.target)
        limitNotice = null
    }

    fun upsertEntries(incoming: List<AiGlossaryEntry>): Boolean {
        if (incoming.isEmpty()) return false
        val byKey = entries.associateByTo(LinkedHashMap()) { AiTranslateRules.entryKey(it) }
        var rejected = 0
        for (entry in incoming) {
            val key = AiTranslateRules.entryKey(entry)
            if (key !in byKey && byKey.size >= AiTranslateRules.MAX_GLOSSARY_ENTRIES) {
                rejected++
                continue
            }
            byKey[key] = entry
        }
        entries = byKey.values.toList()
        limitNotice = if (rejected > 0) "已达上限 ${AiTranslateRules.MAX_GLOSSARY_ENTRIES} 条，忽略新增 $rejected 条" else null
        return rejected == 0
    }

    fun submitSingle() {
        val src = AiTranslateRules.cleanToken(sourceInput.text, AiTranslateRules.MAX_GLOSSARY_SOURCE_LEN)
        val dst = AiTranslateRules.cleanToken(targetInput.text, AiTranslateRules.MAX_GLOSSARY_TARGET_LEN)
        if (dst.isEmpty()) return
        val currentEditKey = editingKey
        if (currentEditKey != null) {
            val editIdx = entries.indexOfFirst { AiTranslateRules.entryKey(it) == currentEditKey }
            if (editIdx >= 0) {
                val updated = entries[editIdx].copy(source = src, target = dst)
                val newKey = AiTranslateRules.entryKey(updated)
                val next = ArrayList<AiGlossaryEntry>(entries.size)
                entries.forEachIndexed { idx, item ->
                    val itemKey = AiTranslateRules.entryKey(item)
                    when {
                        idx == editIdx -> next.add(updated)
                        itemKey == newKey -> Unit
                        else -> next.add(item)
                    }
                }
                entries = next
                limitNotice = null
                cancelEditing()
                return
            }
            editingKey = null
        }
        if (upsertEntries(listOf(AiGlossaryEntry(source = src, target = dst, enabled = true)))) {
            sourceInput = TextFieldValue("")
            targetInput = TextFieldValue("")
        }
    }

    fun submitBatch() {
        val parsed = AiTranslateRules.parseGlossaryEntries(batchInput.text)
        if (parsed.isEmpty()) return
        if (upsertEntries(parsed)) {
            batchInput = TextFieldValue("")
            batchMode = false
        }
    }

    val enabledCount = entries.count { it.enabled }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val dialogShape = RoundedCornerShape(Tokens.Radius.Dialog)
        val cardShape = RoundedCornerShape(Tokens.Radius.PanelCard)
        val inputShape = RoundedCornerShape(Tokens.Radius.PanelControl)
        Column(
            Modifier
                .padding(16.dp)
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .heightIn(max = 600.dp)
                .popoverEnterMotion(reduced = reduced, offsetYDp = 8f)
                .softDropShadow(Tokens.Elevation.Overlay, Tokens.Radius.Dialog)
                .clip(dialogShape)
                .background(Tokens.Color.PanelCanvas)
                .onPreviewKeyEvent { ev ->
                    // CONSTRAINT: IME 组合态按 Esc 用于取消候选词，不可抢先关闭弹窗丢失未保存词表。
                    if (!isComposing && ev.type == KeyEventType.KeyDown && ev.key == Key.Escape) {
                        if (editingKey != null) {
                            cancelEditing()
                        } else {
                            onDismiss()
                        }
                        true
                    } else {
                        false
                    }
                }
                .padding(20.dp)
                .testTag("reader-glossary-dialog"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    MixText(
                        text = "翻译术语词表",
                        style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                        color = Tokens.Color.TextPrimary,
                    )
                    MixText(
                        text = "OCR 按页命中注入 · 跨源与跨机通用",
                        style = Tokens.Type.Caption.toTextStyle().copy(fontSize = 11.5.sp),
                        color = Tokens.Color.TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val closeInteraction = remember { MutableInteractionSource() }
                val closeHover by closeInteraction.collectIsHoveredAsState()
                val closeBgState = rememberPacedColorState(
                    targetValue = if (closeHover) {
                        Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.PanelCard)
                    } else {
                        Tokens.Color.PanelCard
                    },
                    durationMs = Tokens.Motion.HoverMs,
                    reduced = reduced,
                )
                Box(
                    Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .drawBehind { drawRect(closeBgState.value) }
                        .hoverable(closeInteraction)
                        .clickable(interactionSource = closeInteraction, indication = null, onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        DockIcons.Close,
                        contentDescription = "关闭",
                        tint = Tokens.Color.TextSecondary,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(Tokens.Color.PanelCard)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    MixText(
                        text = when {
                            batchMode -> "批量粘贴导入"
                            editingKey != null -> "编辑词条"
                            else -> "添加词条"
                        },
                        style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        color = Tokens.Color.TextPrimary,
                    )
                    if (editingKey != null && !batchMode) {
                        MixText(
                            text = "取消编辑",
                            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                            color = Tokens.Color.TextSecondary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = ::cancelEditing,
                                )
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                .testTag("reader-glossary-cancel-edit-btn"),
                        )
                    } else {
                        MixText(
                            text = if (batchMode) "单条添加" else "批量导入",
                            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                            color = Tokens.Color.AccentText,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = { batchMode = !batchMode },
                                )
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                if (batchMode) {
                    GlossaryTextInput(
                        value = batchInput,
                        onValueChange = { batchInput = it },
                        placeholder = "每行一条，如：\n五条悟=五条悟\n領域展開->领域展开\n# 井号开头表示暂不启用",
                        singleLine = false,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 72.dp, max = 112.dp)
                            .clip(inputShape)
                            .background(Tokens.Color.PanelCanvas)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        GlossaryActionButton(
                            label = "解析并合并",
                            primary = true,
                            enabled = batchInput.text.isNotBlank(),
                            onClick = ::submitBatch,
                        )
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        GlossaryTextInput(
                            value = sourceInput,
                            onValueChange = { sourceInput = it },
                            placeholder = "原词（留空为通用规则）",
                            modifier = Modifier
                                .weight(1f)
                                .clip(inputShape)
                                .background(Tokens.Color.PanelCanvas)
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                                .testTag("reader-glossary-source-input"),
                        )
                        MixText(
                            text = "→",
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextTertiary,
                        )
                        GlossaryTextInput(
                            value = targetInput,
                            onValueChange = { targetInput = it },
                            placeholder = "固定译名",
                            modifier = Modifier
                                .weight(1f)
                                .clip(inputShape)
                                .background(Tokens.Color.PanelCanvas)
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                                .onPreviewKeyEvent { ev ->
                                    if (targetInput.composition == null &&
                                        ev.type == KeyEventType.KeyDown &&
                                        (ev.key == Key.Enter || ev.key == Key.NumPadEnter)
                                    ) {
                                        submitSingle()
                                        true
                                    } else {
                                        false
                                    }
                                }
                                .testTag("reader-glossary-target-input"),
                        )
                        GlossaryActionButton(
                            label = if (editingKey != null) "更新" else "添加",
                            primary = true,
                            enabled = targetInput.text.isNotBlank(),
                            modifier = Modifier.testTag("reader-glossary-add-btn"),
                            onClick = ::submitSingle,
                        )
                    }
                }
                limitNotice?.let { notice ->
                    MixText(
                        text = notice,
                        style = Tokens.Type.Caption.toTextStyle().copy(fontSize = 11.sp),
                        color = Tokens.Color.Warning,
                    )
                }
            }

            if (suggestedNames.isNotEmpty()) {
                val entrySourceKeys = remember(entries) {
                    entries.mapNotNull { e ->
                        e.source.takeIf { it.isNotBlank() }?.let(AiTranslateRules::normalizeGlossaryText)
                    }.toSet()
                }
                val keyedCandidates = remember(suggestedNames) {
                    suggestedNames.map { it to AiTranslateRules.normalizeGlossaryText(it.original) }
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(cardShape)
                        .background(Tokens.Color.PanelCard)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        MixText(
                            text = copiedNotice ?: "本次阅读疑似人名（关闭阅读器清空）",
                            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                            color = if (copiedNotice != null) Tokens.Color.Success else Tokens.Color.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        val clearInteraction = remember { MutableInteractionSource() }
                        val clearHover by clearInteraction.collectIsHoveredAsState()
                        val clearBgState = rememberPacedColorState(
                            targetValue = if (clearHover) {
                                Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.PanelCard)
                            } else {
                                Tokens.Color.PanelCard
                            },
                            durationMs = Tokens.Motion.HoverMs,
                            reduced = reduced,
                        )
                        MixText(
                            text = "清空",
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextSecondary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .drawBehind { drawRect(clearBgState.value) }
                                .hoverable(clearInteraction)
                                .clickable(
                                    interactionSource = clearInteraction,
                                    indication = null,
                                    onClick = onClearSuggestedNames,
                                )
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 104.dp)
                            .verticalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        keyedCandidates.forEach { (candidate, normKey) ->
                            val alreadyInEntries = normKey in entrySourceKeys
                            val canQuickAdd = !alreadyInEntries && candidate.translated.isNotBlank()
                            val chipInteraction = remember(normKey) { MutableInteractionSource() }
                            val chipHover by chipInteraction.collectIsHoveredAsState()
                            val chipBgState = rememberPacedColorState(
                                targetValue = if (chipHover) {
                                    Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.PanelCanvas)
                                } else {
                                    Tokens.Color.PanelCanvas
                                },
                                durationMs = Tokens.Motion.HoverMs,
                                reduced = reduced,
                            )
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                                    .drawBehind { drawRect(chipBgState.value) }
                                    .hoverable(chipInteraction)
                                    .clickable(
                                        interactionSource = chipInteraction,
                                        indication = null,
                                        onClick = {
                                            runCatching {
                                                val sel = java.awt.datatransfer.StringSelection(candidate.original)
                                                java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(sel, null)
                                            }
                                            batchMode = false
                                            editingKey = null
                                            sourceInput = TextFieldValue(candidate.original)
                                            if (candidate.translated.isNotBlank() && targetInput.text.isBlank()) {
                                                targetInput = TextFieldValue(candidate.translated)
                                            }
                                            copiedNotice = "已复制「${candidate.original}」"
                                        },
                                    )
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                                    .alpha(if (alreadyInEntries) 0.55f else 1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                MixText(
                                    text = if (candidate.translated.isNotBlank()) {
                                        "${candidate.original} · ${candidate.translated}"
                                    } else {
                                        candidate.original
                                    },
                                    style = Tokens.Type.Caption.toTextStyle().copy(fontSize = 11.5.sp),
                                    color = Tokens.Color.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (alreadyInEntries) {
                                    MixText(
                                        text = "✓",
                                        style = Tokens.Type.Caption.toTextStyle().copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                        color = Tokens.Color.Success,
                                    )
                                } else if (canQuickAdd) {
                                    MixText(
                                        text = "+",
                                        style = Tokens.Type.Caption.toTextStyle().copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                        color = Tokens.Color.AccentText,
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .clickable(
                                                interactionSource = remember { MutableInteractionSource() },
                                                indication = null,
                                                onClick = {
                                                    upsertEntries(
                                                        listOf(
                                                            AiGlossaryEntry(
                                                                source = candidate.original,
                                                                target = candidate.translated,
                                                                enabled = true,
                                                            ),
                                                        ),
                                                    )
                                                },
                                            )
                                            .padding(horizontal = 3.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .clip(cardShape)
                    .background(Tokens.Color.PanelCard)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    MixText(
                        text = "共 ${entries.size} 条 · 已启用 $enabledCount 条",
                        style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        color = Tokens.Color.TextSecondary,
                    )
                    if (entries.isNotEmpty()) {
                        MixText(
                            text = "清空",
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.Danger,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = {
                                        entries = emptyList()
                                        if (editingKey != null) cancelEditing()
                                        limitNotice = null
                                    },
                                )
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                if (entries.isEmpty()) {
                    Box(
                        Modifier.fillMaxWidth().heightIn(min = 84.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        MixText(
                            text = "暂无术语，添加后仅在当前页 OCR 命中时注入提示词",
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextTertiary,
                        )
                    }
                } else {
                    val listState = rememberLazyListState()
                    val canScroll by remember {
                        derivedStateOf { listState.canScrollForward || listState.canScrollBackward }
                    }
                    val keyedEntries = remember(entries) {
                        entries.map { AiTranslateRules.entryKey(it) to it }
                    }
                    Box(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(min = 72.dp, max = 216.dp)) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxWidth().padding(end = if (canScroll) 12.dp else 0.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            items(
                                items = keyedEntries,
                                key = { it.first },
                            ) { (key, entry) ->
                                GlossaryEntryRow(
                                    entry = entry,
                                    editing = editingKey == key,
                                    reduced = reduced,
                                    onToggle = {
                                        entries = entries.map { cur ->
                                            if (AiTranslateRules.entryKey(cur) == key) cur.copy(enabled = !cur.enabled) else cur
                                        }
                                    },
                                    onEdit = { startEditing(key, entry) },
                                    onDelete = {
                                        if (editingKey == key) cancelEditing()
                                        entries = entries.filterNot { AiTranslateRules.entryKey(it) == key }
                                        limitNotice = null
                                    },
                                )
                            }
                        }
                        if (canScroll) {
                            VerticalScrollbar(
                                adapter = rememberScrollbarAdapter(listState),
                                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                            )
                        }
                    }
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(Tokens.Color.PanelCard)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { glossaryInVision = !glossaryInVision },
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MixText(
                    text = "视觉直译（无 OCR）时附带已启用词条（最多 ${AiTranslateRules.MAX_PROMPT_GLOSSARY_TERMS} 条）",
                    style = Tokens.Type.Caption.toTextStyle().copy(fontSize = 12.sp),
                    color = Tokens.Color.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (glossaryInVision) Tokens.Color.Accent else Tokens.Color.PanelCanvas)
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                ) {
                    MixText(
                        text = if (glossaryInVision) "已开启" else "已关闭",
                        style = Tokens.Type.Caption.toTextStyle().copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                        color = if (glossaryInVision) Tokens.Color.OnAccent else Tokens.Color.TextSecondary,
                    )
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlossaryActionButton(label = "取消", primary = false, enabled = true, onClick = onDismiss)
                GlossaryActionButton(
                    label = "保存并生效",
                    primary = true,
                    enabled = true,
                    modifier = Modifier.testTag("reader-glossary-save-btn"),
                    onClick = {
                        if (editingKey != null && targetInput.text.isNotBlank()) {
                            submitSingle()
                        }
                        onSave(AiTranslateRules.encodeGlossaryEntries(entries), glossaryInVision)
                    },
                )
            }
        }
    }
}

@Composable
private fun GlossaryEntryRow(
    entry: AiGlossaryEntry,
    editing: Boolean,
    reduced: Boolean,
    onToggle: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val rowInteraction = remember { MutableInteractionSource() }
    val rowHover by rowInteraction.collectIsHoveredAsState()
    val rowBgState = rememberPacedColorState(
        targetValue = when {
            editing -> Tokens.Color.AccentSoft.compositeOver(Tokens.Color.PanelCanvas)
            rowHover -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.PanelCanvas)
            else -> Tokens.Color.PanelCanvas
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .drawBehind { drawRect(rowBgState.value) }
            .hoverable(rowInteraction)
            .clickable(interactionSource = rowInteraction, indication = null, onClick = onToggle)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (entry.enabled) Tokens.Color.Indicator else Tokens.Color.TextTertiary.copy(alpha = 0.45f)),
        )
        MixText(
            text = if (entry.source.isNotBlank()) "${entry.source} → ${entry.target}" else entry.target,
            style = Tokens.Type.Body.toTextStyle().copy(fontSize = 12.5.sp),
            color = Tokens.Color.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).alpha(if (entry.enabled) 1f else 0.48f),
        )
        MixText(
            text = "编辑",
            style = Tokens.Type.Caption.toTextStyle().copy(fontSize = 11.sp),
            color = Tokens.Color.AccentText,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onEdit,
                )
                .padding(horizontal = 6.dp, vertical = 2.dp)
                .testTag("reader-glossary-edit-btn"),
        )
        MixText(
            text = "删除",
            style = Tokens.Type.Caption.toTextStyle().copy(fontSize = 11.sp),
            color = Tokens.Color.Danger,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDelete,
                )
                .padding(horizontal = 6.dp, vertical = 2.dp)
                .testTag("reader-glossary-delete-btn"),
        )
    }
}

@Composable
private fun GlossaryTextInput(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    placeholder: String,
    singleLine: Boolean = true,
    modifier: Modifier = Modifier,
) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = singleLine,
        textStyle = Tokens.Type.Body.toTextStyle().copy(color = Tokens.Color.TextPrimary, fontSize = 12.5.sp),
        cursorBrush = SolidColor(Tokens.Color.Indicator),
        modifier = modifier,
        decorationBox = { inner ->
            Box(contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart) {
                if (value.text.isEmpty()) {
                    MixText(
                        text = placeholder,
                        style = Tokens.Type.Caption.toTextStyle().copy(fontSize = 12.sp),
                        color = Tokens.Color.TextTertiary,
                    )
                }
                inner()
            }
        },
    )
}

@Composable
private fun GlossaryActionButton(
    label: String,
    primary: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = if (primary) Tokens.Color.Accent else Tokens.Color.PanelCard
    val fg = if (primary) Tokens.Color.OnAccent else Tokens.Color.TextPrimary
    Box(
        modifier
            .alpha(if (enabled) 1f else 0.45f)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = label,
            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
            color = fg,
        )
    }
}
