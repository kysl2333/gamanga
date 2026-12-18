package app.gamanga.desktop.ui.library

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import app.gamanga.desktop.data.FavoriteFilter
import app.gamanga.desktop.data.ReadStatusFilter
import app.gamanga.desktop.data.SmartCollectionRule
import app.gamanga.desktop.data.TagFilterMode
import app.gamanga.desktop.model.MangaTag
import app.gamanga.desktop.model.SmartCollection

/**
 * 筛选抽屉内标签拖拽重排会话状态与命中计算模型。
 *
 * CONSTRAINT: 仅在非拖拽态同步外部标签列表；命中目标胶囊后立即更新顺序并补偿 `dragDelta`，
 * 避免父级重排后拖拽中的标签发生视觉跳变。
 */
internal class TagDragReorderState(
    initialTags: List<MangaTag> = emptyList(),
) {
    var orderedTags: List<MangaTag> by mutableStateOf(initialTags.toList())
        private set

    var draggingTagId: String? by mutableStateOf(null)
        private set

    var dragDelta: Offset by mutableStateOf(Offset.Zero)
        private set

    private val chipBounds = LinkedHashMap<String, Rect>()

    fun isDragging(tagId: String): Boolean = draggingTagId == tagId

    private fun pruneBounds() {
        val activeIds = orderedTags.mapTo(HashSet(orderedTags.size)) { it.id }
        chipBounds.keys.retainAll(activeIds)
    }

    fun syncTags(tags: List<MangaTag>) {
        val activeDragId = draggingTagId
        if (activeDragId == null || tags.none { it.id == activeDragId }) {
            if (activeDragId != null) {
                draggingTagId = null
                dragDelta = Offset.Zero
            }
            orderedTags = tags.toList()
            pruneBounds()
        }
    }

    fun updateChipBounds(tagId: String, bounds: Rect) {
        // CONSTRAINT: 仅记录当前活跃有序标签的布局矩形，忽略已删标签晚到的布局回调。
        if (orderedTags.any { it.id == tagId }) {
            chipBounds[tagId] = bounds
        }
    }

    fun removeChipBounds(tagId: String) {
        chipBounds.remove(tagId)
        if (draggingTagId == tagId) {
            draggingTagId = null
            dragDelta = Offset.Zero
        }
    }

    fun onManageModeChanged(manageMode: Boolean) {
        if (!manageMode) {
            draggingTagId = null
            dragDelta = Offset.Zero
        }
    }

    fun startDrag(tagId: String) {
        draggingTagId = tagId
        dragDelta = Offset.Zero
    }

    /**
     * 按增量位移推进拖拽会话；若拖拽中心落入其他标签胶囊区域则就地重排并返回 true。
     */
    fun dragBy(tagId: String, dragAmount: Offset): Boolean {
        if (draggingTagId != tagId) return false
        dragDelta += dragAmount
        val activeIds = orderedTags.mapTo(HashSet(orderedTags.size)) { it.id }
        if (tagId !in activeIds) return false
        val currentRect = chipBounds[tagId] ?: return false
        val center = currentRect.center + dragDelta
        // CONSTRAINT: 以当前活跃有序标签 ID 集合作为唯一权威命中过滤条件，防止已删标签旧矩形拦截命中。
        val targetId = chipBounds.entries.firstOrNull { (otherId, rect) ->
            otherId != tagId && otherId in activeIds && rect.contains(center)
        }?.key ?: return false

        val fromIdx = orderedTags.indexOfFirst { it.id == tagId }
        val toIdx = orderedTags.indexOfFirst { it.id == targetId }
        if (fromIdx == -1 || toIdx == -1 || fromIdx == toIdx) return false

        val targetRect = chipBounds[targetId]
        val reordered = orderedTags.toMutableList()
        val moved = reordered.removeAt(fromIdx)
        reordered.add(toIdx, moved)
        orderedTags = reordered
        if (targetRect != null) {
            dragDelta -= (targetRect.center - currentRect.center)
        }
        return true
    }

    /** 结束当前标签拖拽并返回确认后的标签 ID 顺序；若当前未拖拽该标签则返回 null。 */
    fun finishDrag(tagId: String): List<String>? {
        if (draggingTagId != tagId) return null
        val committedOrder = orderedTags.map { it.id }
        draggingTagId = null
        dragDelta = Offset.Zero
        return committedOrder
    }

    /** 取消当前标签拖拽并恢复外部基准标签顺序；若当前未拖拽该标签则返回 false。 */
    fun cancelDrag(tagId: String, fallbackTags: List<MangaTag>): Boolean {
        if (draggingTagId != tagId) return false
        orderedTags = fallbackTags.toList()
        draggingTagId = null
        dragDelta = Offset.Zero
        pruneBounds()
        return true
    }
}

/**
 * 筛选抽屉内智能合集展示顺序：固定到筛选栏（`pinToBar == true`）的合集置顶，
 * 组内严格保持原有顺序（`sortOrder ASC, updatedAt DESC`）。
 *
 * CONSTRAINT: 仅在筛选抽屉展示层稳定分组，不修改全局 SQL/仓储/备份查询排序。
 */
internal fun orderSmartCollectionsForDrawer(
    collections: List<SmartCollection>,
): List<SmartCollection> {
    if (collections.size <= 1) return collections
    val (pinned, unpinned) = collections.partition { it.pinToBar }
    return if (pinned.isEmpty() || unpinned.isEmpty()) collections else pinned + unpinned
}

/** 智能合集草稿保存前校验结果。 */
internal sealed interface SmartCollectionDraftValidation {
    data class Valid(
        val trimmedName: String,
        val rule: SmartCollectionRule,
        val pinned: Boolean,
    ) : SmartCollectionDraftValidation

    data class Invalid(val errorMessage: String) : SmartCollectionDraftValidation
}

/**
 * 新建/保存智能合集草稿状态，集中负责与 [SmartCollectionRule] 的双向转换、摘要生成、校验与复位。
 *
 * CONSTRAINT: 透传 `excludeTagIds` 且在仅有 `includeAnyTagIds` 时默认切至 `TagFilterMode.OR`，
 * 保持既有筛选规则往返语义不变。
 */
internal data class SmartCollectionDraftState(
    val name: String = "",
    val pinned: Boolean = true,
    val errorText: String? = null,
    val readStatus: ReadStatusFilter = ReadStatusFilter.ALL,
    val favorite: FavoriteFilter = FavoriteFilter.ALL,
    val selectedCategoryIds: Set<String> = emptySet(),
    val selectedTagIds: Set<String> = emptySet(),
    val tagMode: TagFilterMode = TagFilterMode.AND,
    val excludeTagIds: Set<String> = emptySet(),
) {
    fun toRule(): SmartCollectionRule = SmartCollectionRule(
        favorite = favorite,
        readStatus = readStatus,
        includeAllCategoryIds = selectedCategoryIds,
        includeAllTagIds = if (tagMode == TagFilterMode.AND) selectedTagIds else emptySet(),
        includeAnyTagIds = if (tagMode == TagFilterMode.OR) selectedTagIds else emptySet(),
        excludeTagIds = excludeTagIds,
    )

    fun summary(): String = formatRuleSummary(toRule())

    fun withName(nextName: String): SmartCollectionDraftState = copy(
        name = nextName,
        errorText = if (errorText != null) null else errorText,
    )

    fun withReadStatus(status: ReadStatusFilter): SmartCollectionDraftState = copy(readStatus = status)

    fun withFavorite(nextFavorite: FavoriteFilter): SmartCollectionDraftState = copy(favorite = nextFavorite)

    fun toggleCategory(categoryId: String): SmartCollectionDraftState = copy(
        selectedCategoryIds = if (categoryId in selectedCategoryIds) {
            selectedCategoryIds - categoryId
        } else {
            selectedCategoryIds + categoryId
        },
    )

    fun toggleTag(tagId: String): SmartCollectionDraftState = copy(
        selectedTagIds = if (tagId in selectedTagIds) {
            selectedTagIds - tagId
        } else {
            selectedTagIds + tagId
        },
    )

    fun toggleTagMode(): SmartCollectionDraftState = copy(
        tagMode = if (tagMode == TagFilterMode.AND) TagFilterMode.OR else TagFilterMode.AND,
    )

    fun togglePinned(): SmartCollectionDraftState = copy(pinned = !pinned)

    fun withError(message: String?): SmartCollectionDraftState = copy(errorText = message)

    fun resetFromRule(rule: SmartCollectionRule): SmartCollectionDraftState = fromRule(
        rule = rule,
        name = name,
        pinned = pinned,
    )

    fun validateForSave(): SmartCollectionDraftValidation {
        val trimmed = name.trim()
        return if (trimmed.isEmpty()) {
            SmartCollectionDraftValidation.Invalid("请输入合集名称")
        } else {
            SmartCollectionDraftValidation.Valid(
                trimmedName = trimmed,
                rule = toRule(),
                pinned = pinned,
            )
        }
    }

    companion object {
        fun fromRule(
            rule: SmartCollectionRule,
            name: String = "",
            pinned: Boolean = true,
        ): SmartCollectionDraftState = SmartCollectionDraftState(
            name = name,
            pinned = pinned,
            errorText = null,
            readStatus = rule.readStatus,
            favorite = rule.favorite,
            selectedCategoryIds = rule.includeAllCategoryIds + rule.includeAnyCategoryIds,
            selectedTagIds = rule.includeAllTagIds + rule.includeAnyTagIds,
            tagMode = if (rule.includeAnyTagIds.isNotEmpty() && rule.includeAllTagIds.isEmpty()) {
                TagFilterMode.OR
            } else {
                TagFilterMode.AND
            },
            excludeTagIds = rule.excludeTagIds,
        )

        fun formatRuleSummary(rule: SmartCollectionRule): String = buildList {
            if (rule.favorite == FavoriteFilter.ONLY_FAVORITE) add("仅收藏")
            if (rule.favorite == FavoriteFilter.NOT_FAVORITE) add("未收藏")
            if (rule.readStatus != ReadStatusFilter.ALL) {
                add(
                    when (rule.readStatus) {
                        ReadStatusFilter.ALL -> ""
                        ReadStatusFilter.UNREAD -> "未读"
                        ReadStatusFilter.READING -> "在读"
                        ReadStatusFilter.COMPLETED -> "已读完"
                    },
                )
            }
            val catCount = rule.includeAllCategoryIds.size + rule.includeAnyCategoryIds.size
            if (catCount > 0) add("分类 $catCount 个")
            if (rule.includeAllTagIds.isNotEmpty()) add("标签 ${rule.includeAllTagIds.size} 个（且）")
            if (rule.includeAnyTagIds.isNotEmpty()) add("标签 ${rule.includeAnyTagIds.size} 个（或）")
            if (rule.excludeTagIds.isNotEmpty()) add("排除 ${rule.excludeTagIds.size} 个标签")
        }.joinToString(" · ").ifBlank { "全部书架（未限定条件）" }
    }
}
