package app.gamanga.desktop.ui.reader

import androidx.compose.ui.geometry.Offset
import org.junit.Test
import kotlin.test.assertEquals

class ReaderMagnifierTest {

    @Test
    fun `keeps pointer center inside comfortable viewport bounds`() {
        val center = computeMagnifierCenter(
            pointer = Offset(400f, 300f),
            viewportWidth = 800f,
            viewportHeight = 600f,
            lensRadius = 110f,
            margin = 12f,
        )
        assertEquals(400f, center.x, 1e-3f)
        assertEquals(300f, center.y, 1e-3f)
    }

    @Test
    fun `clamps lens center to all four viewport edges`() {
        val topLeft = computeMagnifierCenter(
            pointer = Offset(10f, 5f),
            viewportWidth = 800f,
            viewportHeight = 600f,
            lensRadius = 110f,
            margin = 12f,
        )
        assertEquals(122f, topLeft.x, 1e-3f)
        assertEquals(122f, topLeft.y, 1e-3f)

        val bottomRight = computeMagnifierCenter(
            pointer = Offset(795f, 595f),
            viewportWidth = 800f,
            viewportHeight = 600f,
            lensRadius = 110f,
            margin = 12f,
        )
        assertEquals(678f, bottomRight.x, 1e-3f)
        assertEquals(478f, bottomRight.y, 1e-3f)
    }

    @Test
    fun `falls back to viewport center when viewport is narrower than lens`() {
        val center = computeMagnifierCenter(
            pointer = Offset(20f, 15f),
            viewportWidth = 180f,
            viewportHeight = 140f,
            lensRadius = 110f,
            margin = 12f,
        )
        assertEquals(90f, center.x, 1e-3f)
        assertEquals(70f, center.y, 1e-3f)
    }

    @Test
    fun `anchoredPan clamps left-margin cursor to rendered page edge instead of pulling away`() {
        val panAtMargin = ReaderZoomMath.anchoredPan(
            oldZoom = 1.0f,
            newZoom = 2.2f,
            oldPan = Offset.Zero,
            anchor = Offset(100f, 450f),
            viewportWpx = 1600f,
            viewportHpx = 900f,
            limitX = 80f,
            limitY = 540f,
            baseContentWpx = 800f,
            baseContentHpx = 900f,
        )
        val panAtPageEdge = ReaderZoomMath.anchoredPan(
            oldZoom = 1.0f,
            newZoom = 2.2f,
            oldPan = Offset.Zero,
            anchor = Offset(400f, 450f),
            viewportWpx = 1600f,
            viewportHpx = 900f,
            limitX = 80f,
            limitY = 540f,
            baseContentWpx = 800f,
            baseContentHpx = 900f,
        )
        assertEquals(panAtPageEdge.x, panAtMargin.x, 1e-3f)
        assertEquals(80f, panAtMargin.x, 1e-3f)
    }

    @Test
    fun `zoomPanSync preserves rendered pan on consecutive zoom start frame without flashing to zero`() {
        val sync = ZoomPanSyncState(lastZoom = 1.0f, lastAnchorSeq = 0L)
        val anchor = Offset(520f, 260f)

        sync.beginZoomTarget(
            currentRenderedZoom = 1.0f,
            currentRenderedPan = Offset.Zero,
            newTargetZoom = 1.5f,
            newAnchor = anchor,
            newAnchorSeq = 1L,
        )
        val panAfterFirstZoom = sync.resolveManualPan(
            z = 1.5f,
            limitX = 200f,
            limitY = 225f,
            viewportWpx = 1600f,
            viewportHpx = 900f,
            baseContentWpx = 800f,
            baseContentHpx = 900f,
            isGuided = false,
        )
        assertEquals(140f, panAfterFirstZoom.x, 1e-2f)
        assertEquals(95f, panAfterFirstZoom.y, 1e-2f)

        sync.beginZoomTarget(
            currentRenderedZoom = sync.lastZoom,
            currentRenderedPan = sync.lastPan,
            newTargetZoom = 1.7f,
            newAnchor = anchor,
            newAnchorSeq = 2L,
        )
        val firstFrameOfSecondZoom = sync.resolveManualPan(
            z = 1.5f,
            limitX = 200f,
            limitY = 225f,
            viewportWpx = 1600f,
            viewportHpx = 900f,
            baseContentWpx = 800f,
            baseContentHpx = 900f,
            isGuided = false,
        )
        assertEquals(panAfterFirstZoom.x, firstFrameOfSecondZoom.x, 1e-3f)
        assertEquals(panAfterFirstZoom.y, firstFrameOfSecondZoom.y, 1e-3f)
        assertEquals(panAfterFirstZoom.x, sync.lastPan.x, 1e-3f)
        assertEquals(panAfterFirstZoom.y, sync.lastPan.y, 1e-3f)
    }

    @Test
    fun `zoomPanSync continues seamlessly from left-drag pan into next zoom and guards non-finite limits`() {
        val sync = ZoomPanSyncState(lastZoom = 1.6f, lastAnchorSeq = 1L)
        sync.recordDragPan(Offset(120f, -80f), currentZoom = 1.6f)

        sync.beginZoomTarget(
            currentRenderedZoom = sync.lastZoom,
            currentRenderedPan = sync.lastPan,
            newTargetZoom = 1.8f,
            newAnchor = Offset(800f, 450f),
            newAnchorSeq = 2L,
        )
        val startFrame = sync.resolveManualPan(
            z = 1.6f,
            limitX = 300f,
            limitY = 300f,
            viewportWpx = 1600f,
            viewportHpx = 900f,
            baseContentWpx = 800f,
            baseContentHpx = 900f,
            isGuided = false,
        )
        assertEquals(120f, startFrame.x, 1e-3f)
        assertEquals(-80f, startFrame.y, 1e-3f)

        val shrunk = sync.resolveManualPan(
            z = 1.6f,
            limitX = 50f,
            limitY = 40f,
            viewportWpx = 1600f,
            viewportHpx = 900f,
            baseContentWpx = 800f,
            baseContentHpx = 900f,
            isGuided = true,
        )
        assertEquals(50f, shrunk.x, 1e-3f)
        assertEquals(-40f, shrunk.y, 1e-3f)
        assertEquals(50f, sync.anchorStartPan.x, 1e-3f)

        val guarded = sync.resolveManualPan(
            z = 1.6f,
            limitX = -10f,
            limitY = Float.NaN,
            viewportWpx = 1600f,
            viewportHpx = 900f,
            baseContentWpx = 800f,
            baseContentHpx = 900f,
            isGuided = false,
        )
        assertEquals(0f, guarded.x, 1e-3f)
        assertEquals(0f, guarded.y, 1e-3f)
    }

    @Test
    fun `zoomPanSync supports seamless transition into guided manual cursor zoom`() {
        val sync = ZoomPanSyncState(lastZoom = 1.8f, lastAnchorSeq = 0L, lastPan = Offset(60f, -40f))
        sync.wasGuided = true
        val anchor = Offset(900f, 360f)
        sync.beginZoomTarget(
            currentRenderedZoom = 1.8f,
            currentRenderedPan = Offset(60f, -40f),
            newTargetZoom = 2.2f,
            newAnchor = anchor,
            newAnchorSeq = 1L,
        )
        val firstFrame = sync.resolveManualPan(
            z = 1.8f,
            limitX = 400f,
            limitY = 400f,
            viewportWpx = 1600f,
            viewportHpx = 900f,
            baseContentWpx = 800f,
            baseContentHpx = 900f,
            isGuided = false,
        )
        assertEquals(60f, firstFrame.x, 1e-3f)
        assertEquals(-40f, firstFrame.y, 1e-3f)
        val endFrame = sync.resolveManualPan(
            z = 2.2f,
            limitX = 600f,
            limitY = 600f,
            viewportWpx = 1600f,
            viewportHpx = 900f,
            baseContentWpx = 800f,
            baseContentHpx = 900f,
            isGuided = false,
        )
        kotlin.test.assertTrue(kotlin.math.abs(endFrame.x - firstFrame.x) > 1f)
    }

    @Test
    fun `liveZoomState clamps range locks first anchor and ignores external sync during drag`() {
        val state = ReaderLiveZoomState(initialZoom = 1.2f)
        state.beginDragZoom(1.2f)
        kotlin.test.assertTrue(state.isDragZooming)
        val seq = state.dragSessionSeq
        assertEquals(1L, seq)

        // 拖拽中外部设置同步不得覆盖当前手势倍率
        state.syncFromSettings(2.0f)
        assertEquals(1.2f, state.liveZoom, 1e-4f)

        // 锁定首次锚点并按等比乘法缩放（不同倍率下同等拖动距离拥有一致视觉速度）
        val step = app.gamanga.desktop.model.ReaderSettings.ZOOM_FACTOR_PER_STEP
        val z1 = state.applyDragZoomDelta(+app.gamanga.desktop.model.ReaderSettings.ZOOM_STEP, Offset(320f, 240f))
        assertEquals(1.2f * step, z1, 1e-4f)
        assertEquals(Offset(320f, 240f), state.dragAnchor)

        // 高倍率（2.5x）同等拖动距离仍按相同倍率比放大，不再越放大越慢
        state.setLiveZoom(2.5f)
        val zHigh = state.applyDragZoomDelta(+app.gamanga.desktop.model.ReaderSettings.ZOOM_STEP, Offset(320f, 240f))
        assertEquals(2.5f * step, zHigh, 1e-4f)

        val z2 = state.applyDragZoomDelta(+10f, Offset(500f, 100f))
        assertEquals(app.gamanga.desktop.model.ReaderSettings.ZOOM_MAX, z2, 1e-4f)
        assertEquals(Offset(320f, 240f), state.dragAnchor)

        val z3 = state.applyDragZoomDelta(-20f, Offset(100f, 800f))
        assertEquals(app.gamanga.desktop.model.ReaderSettings.ZOOM_MIN, z3, 1e-4f)

        val finalZoom = state.endDragZoom()
        kotlin.test.assertFalse(state.isDragZooming)
        assertEquals(app.gamanga.desktop.model.ReaderSettings.ZOOM_MIN, finalZoom, 1e-4f)

        // 结束拖拽后恢复外部同步
        state.syncFromSettings(1.5f)
        assertEquals(1.5f, state.liveZoom, 1e-4f)
    }

    @Test
    fun `liveZoomState unifies wheel multiplicative span and slider instant zoom`() {
        val state = ReaderLiveZoomState(initialZoom = 1.0f)
        // 滚轮缩放保留等比乘法跨度
        val step = app.gamanga.desktop.model.ReaderSettings.ZOOM_FACTOR_PER_STEP
        val target1 = state.applyWheelZoomDelta(app.gamanga.desktop.model.ReaderSettings.ZOOM_STEP, Offset(400f, 300f))
        assertEquals(step, target1, 1e-4f)
        kotlin.test.assertTrue(state.isWheelZooming)
        kotlin.test.assertTrue(state.isLiveZoomActive)

        // 连续滚动累乘目标倍率并以临界阻尼零过冲收敛
        val target2 = state.applyWheelZoomDelta(app.gamanga.desktop.model.ReaderSettings.ZOOM_STEP, Offset(400f, 300f))
        assertEquals(step * step, target2, 1e-3f)
        var converged = false
        repeat(60) {
            if (!converged) {
                converged = state.stepWheelChase(0.016f)
                kotlin.test.assertTrue(state.liveZoom <= target2 + 1e-4f, "临界阻尼缩放不得过冲：${state.liveZoom} > $target2")
            }
        }
        kotlin.test.assertTrue(converged)
        val settled = state.finishWheelZoom()
        assertEquals(target2, settled, 1e-3f)
        kotlin.test.assertFalse(state.isLiveZoomActive)

        // 无极滑块走轻阻尼平滑缓冲，目标值立即锁定并在结束时收敛到位
        state.beginDragZoom(settled)
        assertEquals(2.75f, state.setLiveZoom(2.75f), 1e-4f)
        kotlin.test.assertTrue(state.isDragZooming)
        assertEquals(2.75f, state.endDragZoom(), 1e-4f)
        assertEquals(2.75f, state.liveZoom, 1e-4f)
    }

    @Test
    fun `verticalStripZoomController clamps zoom tracks modes and ignores sync while zooming`() {
        val step = app.gamanga.desktop.model.ReaderSettings.ZOOM_FACTOR_PER_STEP
        val ctrl = VerticalStripZoomController(initialZoom = 1.0f)
        ctrl.applyWheelDelta(+app.gamanga.desktop.model.ReaderSettings.ZOOM_STEP)
        kotlin.test.assertTrue(ctrl.isZooming)
        kotlin.test.assertFalse(ctrl.instantMode)
        assertEquals(step, ctrl.targetZoom, 1e-4f)

        // 缩放进行中外部 settings 同步不得覆写目标倍率
        ctrl.syncFromSettings(2.0f)
        assertEquals(step, ctrl.targetZoom, 1e-4f)

        // 停稳仅提交 zoom 而保留 layoutZoom，且同值回写不得触发覆写重排
        val committed = ctrl.markZoomCommitted()
        kotlin.test.assertFalse(ctrl.isZooming)
        assertEquals(step, committed, 1e-4f)
        assertEquals(1.0f, ctrl.layoutZoom, 1e-4f)
        ctrl.syncFromSettings(committed)
        assertEquals(1.0f, ctrl.layoutZoom, 1e-4f)

        // 滑块改走轻阻尼缓冲（非 instant 阶跃）并夹紧至安全区间
        ctrl.setSliderZoom(9.0f)
        kotlin.test.assertFalse(ctrl.instantMode)
        assertEquals(app.gamanga.desktop.model.ReaderSettings.ZOOM_MAX, ctrl.targetZoom, 1e-4f)
        ctrl.endInteraction()

        val settled = ctrl.markSettled()
        kotlin.test.assertFalse(ctrl.isZooming)
        assertEquals(app.gamanga.desktop.model.ReaderSettings.ZOOM_MAX, settled, 1e-4f)

        ctrl.syncFromSettings(0.6f)
        assertEquals(0.6f, ctrl.currentZoom, 1e-4f)
        assertEquals(0.6f, ctrl.layoutZoom, 1e-4f)
        assertEquals(0.6f, ctrl.targetZoom, 1e-4f)

        // 双轨放大预览：liveScale >= 1f，落位后归 1f
        ctrl.applyVisualZoom(1.2f)
        assertEquals(1.2f, ctrl.currentZoom, 1e-4f)
        assertEquals(0.6f, ctrl.layoutZoom, 1e-4f)
        assertEquals(2.0f, ctrl.liveScale, 1e-4f)
        kotlin.test.assertTrue(ctrl.hasUnsettledPreview)
        ctrl.commitLayoutToCurrent()
        assertEquals(1.2f, ctrl.layoutZoom, 1e-4f)
        assertEquals(1.0f, ctrl.liveScale, 1e-4f)
        kotlin.test.assertFalse(ctrl.hasUnsettledPreview)

        // 右键拖拽缩放改为轻阻尼平滑收敛而非 instant 阶跃
        ctrl.applyDragDelta(+app.gamanga.desktop.model.ReaderSettings.ZOOM_STEP)
        kotlin.test.assertFalse(ctrl.instantMode)
    }

    @Test
    fun `stepCriticallyDampedLogZoom handles invalid inputs reversal and full range without overshoot`() {
        val minZ = app.gamanga.desktop.model.ReaderSettings.ZOOM_MIN
        val maxZ = app.gamanga.desktop.model.ReaderSettings.ZOOM_MAX

        val (sanitized, sanitizedVel) = stepCriticallyDampedLogZoom(Float.NaN, Float.POSITIVE_INFINITY, Float.NaN, Float.NaN, -5f)
        kotlin.test.assertTrue(sanitized in minZ..maxZ)
        kotlin.test.assertTrue(sanitizedVel.isFinite())

        // 0.4x -> 6.0x 全域收敛零过冲
        var z = minZ
        var v = 0f
        repeat(80) {
            val res = stepCriticallyDampedLogZoom(z, v, maxZ, dtSec = 0.016f)
            z = res.first
            v = res.second
            kotlin.test.assertTrue(z in minZ..maxZ)
        }
        assertEquals(maxZ, z, 1e-4f)
        assertEquals(0f, v, 1e-4f)

        // 非零初速反向切目标后稳定收敛至新目标
        z = 2.0f
        v = 4.0f
        repeat(80) {
            val res = stepCriticallyDampedLogZoom(z, v, 1.0f, dtSec = 0.05f)
            z = res.first
            v = res.second
            kotlin.test.assertTrue(z in minZ..maxZ)
        }
        assertEquals(1.0f, z, 1e-4f)
        assertEquals(0f, v, 1e-4f)
    }

    @Test
    fun `clampCrossPanPx and computeCrossPanAfterZoom keep centered strip glitch free`() {
        // 窄于视口恒为 0
        assertEquals(0f, clampCrossPanPx(120f, contentCrossPx = 800f, viewportCrossPx = 1200f), 1e-4f)
        // 宽于视口钳制到 ±(content-viewport)/2
        assertEquals(200f, clampCrossPanPx(500f, contentCrossPx = 1600f, viewportCrossPx = 1200f), 1e-4f)
        assertEquals(-200f, clampCrossPanPx(-500f, contentCrossPx = 1600f, viewportCrossPx = 1200f), 1e-4f)
        // 跨满屏放大：从窄于视口(pan=0)升到宽于视口保持居中(pan=0)
        assertEquals(
            0f,
            computeCrossPanAfterZoom(
                oldPanPx = 0f,
                oldZoom = 1.0f,
                newZoom = 1.5f,
                contentBaseCrossPx = 1000f,
                viewportCrossPx = 1200f,
            ),
            1e-4f,
        )
        // 宽于视口时继续放大等比映射并钳制
        assertEquals(
            150f,
            computeCrossPanAfterZoom(
                oldPanPx = 100f,
                oldZoom = 1.5f,
                newZoom = 2.25f,
                contentBaseCrossPx = 1000f,
                viewportCrossPx = 1200f,
            ),
            1e-4f,
        )
        // 缩回窄于视口立刻归零
        assertEquals(
            0f,
            computeCrossPanAfterZoom(
                oldPanPx = 150f,
                oldZoom = 2.25f,
                newZoom = 1.0f,
                contentBaseCrossPx = 1000f,
                viewportCrossPx = 1200f,
            ),
            1e-4f,
        )
    }

    @Test
    fun `computeVerticalCenterScrollTarget keeps viewport center page locked across zoom range`() {
        val anchor = StripCenterAnchor(
            itemIndex = 5,
            itemFraction = 0.5f,
            baseItemSizePx = 1000f,
            startZoom = 1.0f,
        )
        // 放大到 2.0x：同页中心偏移 = 0.5 * 2000 - 900/2 = 550
        assertEquals(5 to 550, computeVerticalCenterScrollTarget(anchor, newZoom = 2.0f, viewportSizePx = 900f) { 2000 })
        // 缩小到 0.4x：锚点页高 400，中心需向上借用前驱页（每页高 400）250px -> 第 4 页 offset 150
        assertEquals(4 to 150, computeVerticalCenterScrollTarget(anchor, newZoom = 0.4f, viewportSizePx = 900f) { 400 })
        // 再次放大回 1.0x：精确回到原点 (5, 50)
        assertEquals(5 to 50, computeVerticalCenterScrollTarget(anchor, newZoom = 1.0f, viewportSizePx = 900f) { 1000 })
        // 固定尺寸项（如 Divider/footer）不随 zoom 等比放大
        val fixedAnchor = StripCenterAnchor(itemIndex = 2, itemFraction = 0.5f, baseItemSizePx = 80f, startZoom = 1.0f, isFixedSize = true)
        assertEquals(1 to 590, computeVerticalCenterScrollTarget(fixedAnchor, newZoom = 2.0f, viewportSizePx = 900f) { 1000 })
        // 第 0 页向上不足时钳制在 (0, 0)
        val topAnchor = StripCenterAnchor(itemIndex = 0, itemFraction = 0.2f, baseItemSizePx = 500f, startZoom = 1.0f)
        assertEquals(0 to 0, computeVerticalCenterScrollTarget(topAnchor, newZoom = 0.5f, viewportSizePx = 900f) { 500 })
    }

    @Test
    fun `liveZoomState wheel anchor ignores sub-16px cursor jitter`() {
        val state = ReaderLiveZoomState(initialZoom = 1.0f)
        state.applyWheelZoomDelta(app.gamanga.desktop.model.ReaderSettings.ZOOM_STEP, Offset(400f, 300f))
        val seq1 = state.dragSessionSeq
        // 5px 微抖不应重置锚点与会话序号
        state.applyWheelZoomDelta(app.gamanga.desktop.model.ReaderSettings.ZOOM_STEP, Offset(404f, 303f))
        assertEquals(seq1, state.dragSessionSeq)
        assertEquals(Offset(400f, 300f), state.dragAnchor)
        // 超过 16px 显式移动光标后才刷新锚点
        state.applyWheelZoomDelta(app.gamanga.desktop.model.ReaderSettings.ZOOM_STEP, Offset(460f, 300f))
        assertEquals(seq1 + 1L, state.dragSessionSeq)
        assertEquals(Offset(460f, 300f), state.dragAnchor)
    }
}
