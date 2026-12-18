package app.gamanga.desktop.ui.library

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import app.gamanga.desktop.data.FavoriteFilter
import app.gamanga.desktop.data.ReadStatusFilter
import app.gamanga.desktop.data.SmartCollectionRule
import app.gamanga.desktop.data.TagFilterMode
import app.gamanga.desktop.model.MangaTag
import app.gamanga.desktop.model.SmartCollection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryOrgUiStateTest {

    private val tagA = MangaTag(id = "t1", name = "热血", normalizedName = "热血")
    private val tagB = MangaTag(id = "t2", name = "校园", normalizedName = "校园")
    private val tagC = MangaTag(id = "t3", name = "治愈", normalizedName = "治愈")
    private val baseTags = listOf(tagA, tagB, tagC)

    private fun seedHorizontalBounds(state: TagDragReorderState) {
        state.updateChipBounds("t1", Rect(0f, 0f, 80f, 32f))
        state.updateChipBounds("t2", Rect(90f, 0f, 170f, 32f))
        state.updateChipBounds("t3", Rect(180f, 0f, 260f, 32f))
    }

    @Test
    fun dragReorderHitsTargetSwapsAndCommitsOnFinish() {
        val state = TagDragReorderState(baseTags)
        seedHorizontalBounds(state)

        state.startDrag("t1")
        assertTrue(state.isDragging("t1"))
        assertEquals(Offset.Zero, state.dragDelta)

        // 未命中其他胶囊时仅累计位移，不重排
        assertFalse(state.dragBy("t1", Offset(30f, 0f)))
        assertEquals(listOf("t1", "t2", "t3"), state.orderedTags.map { it.id })
        assertEquals(Offset(30f, 0f), state.dragDelta)

        // center = (40, 16) + (85, 0) = (125, 16)，落入 t2 [90..170, 0..32]
        assertTrue(state.dragBy("t1", Offset(55f, 0f)))
        assertEquals(listOf("t2", "t1", "t3"), state.orderedTags.map { it.id })
        // 补偿量 = targetRect.center(130, 16) - currentRect.center(40, 16) = (90, 0)
        assertEquals(Offset(-5f, 0f), state.dragDelta)

        val committed = state.finishDrag("t1")
        assertEquals(listOf("t2", "t1", "t3"), committed)
        assertNull(state.draggingTagId)
        assertEquals(Offset.Zero, state.dragDelta)
    }

    @Test
    fun dragCancelRestoresFallbackOrderAndClearsSession() {
        val state = TagDragReorderState(baseTags)
        seedHorizontalBounds(state)

        state.startDrag("t1")
        assertTrue(state.dragBy("t1", Offset(90f, 0f)))
        assertEquals(listOf("t2", "t1", "t3"), state.orderedTags.map { it.id })

        assertTrue(state.cancelDrag("t1", baseTags))
        assertEquals(listOf("t1", "t2", "t3"), state.orderedTags.map { it.id })
        assertNull(state.draggingTagId)
        assertEquals(Offset.Zero, state.dragDelta)
    }

    @Test
    fun syncTagsIsDeferredDuringActiveDragAndResumesAfterEnd() {
        val state = TagDragReorderState(baseTags)
        val externalUpdated = listOf(tagC, tagB, tagA)

        state.startDrag("t1")
        state.syncTags(externalUpdated)
        assertEquals(listOf("t1", "t2", "t3"), state.orderedTags.map { it.id })

        state.finishDrag("t1")
        state.syncTags(externalUpdated)
        assertEquals(listOf("t3", "t2", "t1"), state.orderedTags.map { it.id })
    }

    @Test
    fun exitingManageModeAndMismatchedTagEventsAreHandledSafely() {
        val state = TagDragReorderState(baseTags)
        seedHorizontalBounds(state)

        state.startDrag("t1")
        assertFalse(state.dragBy("t2", Offset(100f, 0f)))
        assertNull(state.finishDrag("t2"))
        assertFalse(state.cancelDrag("t2", baseTags))

        state.dragBy("t1", Offset(20f, 5f))
        state.onManageModeChanged(false)
        assertNull(state.draggingTagId)
        assertEquals(Offset.Zero, state.dragDelta)
    }

    @Test
    fun deletingMiddleTagPrunesBoundsAndIgnoresLateOverlappingLayoutCallback() {
        val state = TagDragReorderState(baseTags)
        seedHorizontalBounds(state)

        // 删除中间项 t2，t3 补位到 t2 原本占据的 [90..170, 0..32] 区域
        val remaining = listOf(tagA, tagC)
        state.syncTags(remaining)
        state.updateChipBounds("t3", Rect(90f, 0f, 170f, 32f))
        // 模拟已删标签 t2 晚到的重叠布局回调，不得污染命中区
        state.updateChipBounds("t2", Rect(90f, 0f, 170f, 32f))

        state.startDrag("t1")
        // center = (40, 16) + (90, 0) = (130, 16)，必须命中活跃标签 t3 而非已删 t2
        assertTrue(state.dragBy("t1", Offset(90f, 0f)))
        assertEquals(listOf("t3", "t1"), state.orderedTags.map { it.id })
        assertEquals(Offset.Zero, state.dragDelta)
        assertEquals(listOf("t3", "t1"), state.finishDrag("t1"))
    }

    @Test
    fun multiRowDragReordersAcrossRowsAndCancelRestoresFallback() {
        val tagD = MangaTag(id = "t4", name = "悬疑", normalizedName = "悬疑")
        val fourTags = listOf(tagA, tagB, tagC, tagD)
        val state = TagDragReorderState(fourTags)
        // 两行布局：第一行 t1、t2；第二行 t3、t4
        state.updateChipBounds("t1", Rect(0f, 0f, 80f, 32f))
        state.updateChipBounds("t2", Rect(90f, 0f, 170f, 32f))
        state.updateChipBounds("t3", Rect(0f, 40f, 80f, 72f))
        state.updateChipBounds("t4", Rect(90f, 40f, 170f, 72f))

        state.startDrag("t1")
        // 从第一行 t1(40, 16) 跨行拖向第二行 t3(40, 56)
        assertTrue(state.dragBy("t1", Offset(0f, 40f)))
        assertEquals(listOf("t2", "t3", "t1", "t4"), state.orderedTags.map { it.id })
        assertEquals(Offset.Zero, state.dragDelta)

        // 取消拖拽应恢复外部基准顺序并清空会话
        assertTrue(state.cancelDrag("t1", fourTags))
        assertEquals(listOf("t1", "t2", "t3", "t4"), state.orderedTags.map { it.id })
        assertNull(state.draggingTagId)
        assertEquals(Offset.Zero, state.dragDelta)
    }

    @Test
    fun removingActiveDraggedTagAbortsDragSessionSafely() {
        val state = TagDragReorderState(baseTags)
        seedHorizontalBounds(state)

        state.startDrag("t2")
        state.dragBy("t2", Offset(15f, 0f))
        state.syncTags(listOf(tagA, tagC))

        assertNull(state.draggingTagId)
        assertEquals(Offset.Zero, state.dragDelta)
        assertEquals(listOf("t1", "t3"), state.orderedTags.map { it.id })
        assertFalse(state.dragBy("t2", Offset(10f, 0f)))
    }

    @Test
    fun orderSmartCollectionsForDrawerPinsToTopWhilePreservingGroupOrder() {
        fun sc(id: String, pinned: Boolean, sortOrder: Int, updatedAt: Long) = SmartCollection(
            id = id,
            name = id,
            ruleJson = "{}",
            pinToBar = pinned,
            sortOrder = sortOrder,
            updatedAt = updatedAt,
        )

        // 模拟仓储层按 sortOrder ASC, updatedAt DESC 返回的混合列表
        val input = listOf(
            sc("u1", pinned = false, sortOrder = 0, updatedAt = 500L),
            sc("p1", pinned = true, sortOrder = 1, updatedAt = 400L),
            sc("u2", pinned = false, sortOrder = 1, updatedAt = 300L),
            sc("p2", pinned = true, sortOrder = 2, updatedAt = 600L),
            sc("p3", pinned = true, sortOrder = 2, updatedAt = 200L),
            sc("u3", pinned = false, sortOrder = 3, updatedAt = 100L),
        )

        val ordered = orderSmartCollectionsForDrawer(input)
        assertEquals(listOf("p1", "p2", "p3", "u1", "u2", "u3"), ordered.map { it.id })

        // 全固定 / 全未固定 / 空列表 / 单项均保持原序
        val allPinned = listOf(
            sc("p1", pinned = true, sortOrder = 0, updatedAt = 200L),
            sc("p2", pinned = true, sortOrder = 1, updatedAt = 100L),
        )
        assertEquals(allPinned, orderSmartCollectionsForDrawer(allPinned))

        val allUnpinned = listOf(
            sc("u1", pinned = false, sortOrder = 0, updatedAt = 200L),
            sc("u2", pinned = false, sortOrder = 1, updatedAt = 100L),
        )
        assertEquals(allUnpinned, orderSmartCollectionsForDrawer(allUnpinned))
        assertEquals(emptyList(), orderSmartCollectionsForDrawer(emptyList()))
        assertEquals(listOf(allPinned.first()), orderSmartCollectionsForDrawer(listOf(allPinned.first())))
    }

    @Test
    fun smartCollectionDraftRoundTripsAndPreservesExcludedTags() {
        val andRule = SmartCollectionRule(
            favorite = FavoriteFilter.ONLY_FAVORITE,
            readStatus = ReadStatusFilter.READING,
            includeAllCategoryIds = setOf("c1"),
            includeAnyCategoryIds = setOf("c2"),
            includeAllTagIds = setOf("t1", "t2"),
            excludeTagIds = setOf("tx"),
        )
        val andDraft = SmartCollectionDraftState.fromRule(andRule)
        assertEquals(TagFilterMode.AND, andDraft.tagMode)
        assertEquals(setOf("c1", "c2"), andDraft.selectedCategoryIds)
        assertEquals(setOf("t1", "t2"), andDraft.selectedTagIds)
        assertEquals(
            SmartCollectionRule(
                favorite = FavoriteFilter.ONLY_FAVORITE,
                readStatus = ReadStatusFilter.READING,
                includeAllCategoryIds = setOf("c1", "c2"),
                includeAllTagIds = setOf("t1", "t2"),
                includeAnyTagIds = emptySet(),
                excludeTagIds = setOf("tx"),
            ),
            andDraft.toRule(),
        )
        assertEquals("仅收藏 · 在读 · 分类 2 个 · 标签 2 个（且） · 排除 1 个标签", andDraft.summary())

        val orRule = SmartCollectionRule(
            favorite = FavoriteFilter.NOT_FAVORITE,
            readStatus = ReadStatusFilter.UNREAD,
            includeAnyTagIds = setOf("t1", "t3"),
        )
        val orDraft = SmartCollectionDraftState.fromRule(orRule)
        assertEquals(TagFilterMode.OR, orDraft.tagMode)
        assertEquals(orRule, orDraft.toRule())
        assertEquals("未收藏 · 未读 · 标签 2 个（或）", orDraft.summary())
    }

    @Test
    fun smartCollectionDraftMutationsValidationAndResetBehaveConsistently() {
        val emptyDraft = SmartCollectionDraftState.fromRule(SmartCollectionRule())
        assertEquals("全部书架（未限定条件）", emptyDraft.summary())

        val invalid = emptyDraft.withName("   ").validateForSave()
        assertIs<SmartCollectionDraftValidation.Invalid>(invalid)
        assertEquals("请输入合集名称", invalid.errorMessage)

        val edited = emptyDraft
            .withError(invalid.errorMessage)
            .withName("  待补长篇  ")
            .withReadStatus(ReadStatusFilter.COMPLETED)
            .withFavorite(FavoriteFilter.ONLY_FAVORITE)
            .toggleCategory("c1")
            .toggleTag("t1")
            .toggleTag("t2")
            .toggleTagMode()
            .togglePinned()

        assertNull(edited.errorText)
        val valid = edited.validateForSave()
        assertIs<SmartCollectionDraftValidation.Valid>(valid)
        assertEquals("待补长篇", valid.trimmedName)
        assertFalse(valid.pinned)
        assertEquals(
            SmartCollectionRule(
                favorite = FavoriteFilter.ONLY_FAVORITE,
                readStatus = ReadStatusFilter.COMPLETED,
                includeAllCategoryIds = setOf("c1"),
                includeAnyTagIds = setOf("t1", "t2"),
            ),
            valid.rule,
        )

        val reset = edited.resetFromRule(SmartCollectionRule(readStatus = ReadStatusFilter.UNREAD))
        assertEquals("  待补长篇  ", reset.name)
        assertFalse(reset.pinned)
        assertEquals(ReadStatusFilter.UNREAD, reset.readStatus)
        assertEquals(FavoriteFilter.ALL, reset.favorite)
        assertTrue(reset.selectedCategoryIds.isEmpty())
        assertTrue(reset.selectedTagIds.isEmpty())
        assertEquals(TagFilterMode.AND, reset.tagMode)
    }
}
