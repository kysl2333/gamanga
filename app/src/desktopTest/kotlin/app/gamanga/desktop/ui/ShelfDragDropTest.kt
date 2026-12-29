package app.gamanga.desktop.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.ui.library.ShelfDragDropController
import app.gamanga.desktop.ui.library.ShelfDragPayload
import app.gamanga.desktop.ui.library.ShelfDropTarget
import app.gamanga.desktop.ui.library.resolveShelfDropTarget
import app.gamanga.desktop.ui.library.shouldShowFloatingCategoryDropBar
import app.gamanga.desktop.ui.library.shouldStartShelfDrag
import app.gamanga.desktop.ui.settings.computeDockDragStep
import app.gamanga.desktop.ui.shell.NavItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShelfDragDropTest {

    private fun samplePayload(
        id: String = "m1",
        isFavorite: Boolean = false,
    ) = ShelfDragPayload(
        mangaId = id,
        title = "测试漫画",
        coverUri = null,
        source = SourceId.LOCAL,
        coverColorArgb = 0xFF334455L,
        isFavorite = isFavorite,
    )

    @Test
    fun shouldStartShelfDragRespectsThresholdBoundary() {
        assertFalse(shouldStartShelfDrag(Offset.Zero, 10f))
        assertFalse(shouldStartShelfDrag(Offset(6f, 7f), 10f))
        assertTrue(shouldStartShelfDrag(Offset(10f, 0f), 10f))
        assertTrue(shouldStartShelfDrag(Offset(6f, 8f), 10f))
        assertTrue(shouldStartShelfDrag(Offset(-9f, 9f), 10f))
    }

    @Test
    fun resolveShelfDropTargetHandlesHitExpandMissEmptyAndOverlap() {
        val catA = ShelfDropTarget.Category("c1", "追更")
        val catB = ShelfDropTarget.Category("c2", "已完结")
        val emptyCat = ShelfDropTarget.Category("c-empty", "空")
        val targets = linkedMapOf<ShelfDropTarget, Rect>(
            emptyCat to Rect(100f, 100f, 100f, 130f),
            catA to Rect(100f, 100f, 180f, 130f),
            catB to Rect(190f, 100f, 270f, 130f),
        )

        // 空矩形被忽略，单目标内部命中
        assertEquals(catA, resolveShelfDropTarget(Offset(140f, 115f), targets, expandPx = 10f))

        // 容错外扩命中（左边界外 8px）
        assertEquals(catA, resolveShelfDropTarget(Offset(92f, 115f), targets, expandPx = 10f))

        // 超出外扩范围未命中
        assertNull(resolveShelfDropTarget(Offset(89f, 115f), targets, expandPx = 10f))
        assertNull(resolveShelfDropTarget(Offset(400f, 400f), targets, expandPx = 10f))

        // 重叠区域按指针到矩形中心欧氏距离平方最小者消歧
        // catA center=(140,115), catB center=(230,115); 两矩形在 [180..190] 外扩 10px 后重叠
        assertEquals(catA, resolveShelfDropTarget(Offset(183f, 115f), targets, expandPx = 10f))
        assertEquals(catB, resolveShelfDropTarget(Offset(187f, 115f), targets, expandPx = 10f))

        // 边缘滞回：已命中 catA 时，轻度晃出外扩边界 3px 内仍保持命中，避免边界来回闪烁
        assertNull(resolveShelfDropTarget(Offset(88f, 115f), targets, expandPx = 10f, currentHovered = null, hysteresisPx = 4f))
        assertEquals(catA, resolveShelfDropTarget(Offset(88f, 115f), targets, expandPx = 10f, currentHovered = catA, hysteresisPx = 4f))
        assertNull(resolveShelfDropTarget(Offset(85f, 115f), targets, expandPx = 10f, currentHovered = catA, hysteresisPx = 4f))
    }

    @Test
    fun controllerLifecycleTracksDragFinishCancelAndCategoryCleanup() {
        val controller = ShelfDragDropController()
        val cat = ShelfDropTarget.Category("c1", "追更")
        val payload = samplePayload()

        controller.registerTarget(cat, Rect(10f, 10f, 110f, 40f))
        controller.registerTarget(ShelfDropTarget.FavoriteDock, Rect(200f, 500f, 244f, 544f))

        assertFalse(controller.isDragging)
        assertNull(controller.finishDrag())

        controller.beginDrag(payload, Offset(50f, 200f))
        assertTrue(controller.isDragging)
        assertEquals(payload, controller.activeDrag)
        assertEquals(Offset(50f, 200f), controller.pointerInRoot)
        assertNull(controller.hoveredTarget)

        controller.updateDrag(Offset(60f, 25f), expandPx = 10f)
        assertEquals(cat, controller.hoveredTarget)

        controller.updateDrag(Offset(220f, 520f), expandPx = 10f)
        assertEquals(ShelfDropTarget.FavoriteDock, controller.hoveredTarget)

        val finished = controller.finishDrag()
        assertEquals(payload to ShelfDropTarget.FavoriteDock, finished)
        assertFalse(controller.isDragging)
        assertNull(controller.activeDrag)
        assertNull(controller.hoveredTarget)
        assertNull(controller.finishDrag())

        // cancelDrag 清空状态且不产生投放结果
        controller.beginDrag(payload, Offset(60f, 25f))
        controller.updateDrag(Offset(60f, 25f), expandPx = 10f)
        assertEquals(cat, controller.hoveredTarget)
        controller.cancelDrag()
        assertFalse(controller.isDragging)
        assertNull(controller.activeDrag)
        assertNull(controller.hoveredTarget)
        assertNull(controller.finishDrag())

        // unregisterAllCategoryTargets 只清分类热区，保留 FavoriteDock
        controller.unregisterAllCategoryTargets()
        controller.beginDrag(payload, Offset(0f, 0f))
        controller.updateDrag(Offset(60f, 25f), expandPx = 10f)
        assertNull(controller.hoveredTarget)
        controller.updateDrag(Offset(220f, 520f), expandPx = 10f)
        assertEquals(ShelfDropTarget.FavoriteDock, controller.hoveredTarget)
        controller.cancelDrag()
    }

    @Test
    fun ownerScopedRegistrationPreventsFloatingExitFromClearingInlineTargets() {
        val controller = ShelfDragDropController()
        val catA = ShelfDropTarget.Category("c1", "追更")
        val removeCatA = ShelfDropTarget.RemoveFromCategory("c1", "追更")
        val payload = samplePayload()

        // 模拟悬浮分类栏与顶部内联分类栏同时存在，随后悬浮栏退场销毁
        controller.registerTarget(catA, Rect(10f, 10f, 110f, 40f), owner = "inline")
        controller.registerTarget(removeCatA, Rect(120f, 10f, 190f, 40f), owner = "inline")
        controller.registerTarget(catA, Rect(10f, 80f, 110f, 110f), owner = "floating")
        controller.registerTarget(removeCatA, Rect(120f, 80f, 190f, 110f), owner = "floating")

        // 悬浮栏退场清理 floating owner，不得误删 inline owner 注册的热区
        controller.unregisterOwner("floating")

        controller.beginDrag(payload, Offset(0f, 0f))
        controller.updateDrag(Offset(60f, 25f), expandPx = 10f)
        assertEquals(catA, controller.hoveredTarget)
        controller.updateDrag(Offset(155f, 25f), expandPx = 10f)
        assertEquals(removeCatA, controller.hoveredTarget)
        val result = controller.finishDrag()
        assertEquals(payload to removeCatA, result)
    }

    @Test
    fun shouldShowFloatingCategoryDropBarOnlyWhenDraggingAndInlineBarHidden() {
        assertTrue(
            shouldShowFloatingCategoryDropBar(
                isDragging = true,
                showShelfCategories = true,
                hasCategories = true,
                inlineBarVisible = false,
            ),
        )
        assertFalse(
            shouldShowFloatingCategoryDropBar(
                isDragging = true,
                showShelfCategories = true,
                hasCategories = true,
                inlineBarVisible = true,
            ),
        )
        assertFalse(
            shouldShowFloatingCategoryDropBar(
                isDragging = false,
                showShelfCategories = true,
                hasCategories = true,
                inlineBarVisible = false,
            ),
        )
        assertFalse(
            shouldShowFloatingCategoryDropBar(
                isDragging = true,
                showShelfCategories = false,
                hasCategories = true,
                inlineBarVisible = false,
            ),
        )
        assertFalse(
            shouldShowFloatingCategoryDropBar(
                isDragging = true,
                showShelfCategories = true,
                hasCategories = false,
                inlineBarVisible = false,
            ),
        )
    }

    @Test
    fun computeDockDragStepMovesUpDownWithHysteresis() {
        val initial = listOf(NavItem.LIBRARY, NavItem.FAVORITES, NavItem.BROWSE, NavItem.HISTORY, NavItem.SETTINGS)
        val pitch = 52f

        // 向下拖动未越过 0.55 行距阈值时不换位
        val (sameDown, offDown) = computeDockDragStep(initial, NavItem.FAVORITES, visualTopY = 52f + 26f, rowPitchPx = pitch)
        assertEquals(initial, sameDown)
        assertEquals(26f, offDown, 0.01f)

        // 越过 0.55 行距后向下换位 1 格
        val (movedDown, offAfterDown) = computeDockDragStep(initial, NavItem.FAVORITES, visualTopY = 52f + 30f, rowPitchPx = pitch)
        assertEquals(listOf(NavItem.LIBRARY, NavItem.BROWSE, NavItem.FAVORITES, NavItem.HISTORY, NavItem.SETTINGS), movedDown)
        assertEquals(82f - 104f, offAfterDown, 0.01f)

        // 在新位置轻度回撤（未越过 0.55 行距）保持不回弹
        val (stayAfterDown, _) = computeDockDragStep(movedDown, NavItem.FAVORITES, visualTopY = 104f - 26f, rowPitchPx = pitch)
        assertEquals(movedDown, stayAfterDown)

        // 继续向上拖过阈值时向上换位至首行并钳位边界
        val (movedUp, offUp) = computeDockDragStep(movedDown, NavItem.FAVORITES, visualTopY = -20f, rowPitchPx = pitch)
        assertEquals(listOf(NavItem.FAVORITES, NavItem.LIBRARY, NavItem.BROWSE, NavItem.HISTORY, NavItem.SETTINGS), movedUp)
        assertEquals(0f, offUp, 0.01f)
    }
}
