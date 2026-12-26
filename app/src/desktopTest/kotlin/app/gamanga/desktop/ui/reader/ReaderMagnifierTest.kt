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
    fun `anchoredCrossScroll clamps margin cursor cleanly across fill-width boundary`() {
        val scrollAtMargin = ReaderZoomMath.anchoredCrossScroll(
            oldZoom = 1.0f,
            newZoom = 1.8f,
            oldContentSize = 1000f,
            newContentSize = 1800f,
            viewportSize = 1600f,
            oldScroll = 0f,
            cursorPos = 50f,
        )
        assertEquals(0f, scrollAtMargin!!, 1e-3f)

        val scrollAtCenter = ReaderZoomMath.anchoredCrossScroll(
            oldZoom = 1.0f,
            newZoom = 1.8f,
            oldContentSize = 1000f,
            newContentSize = 1800f,
            viewportSize = 1600f,
            oldScroll = 0f,
            cursorPos = 800f,
        )
        assertEquals(100f, scrollAtCenter!!, 1e-3f)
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
    fun `verticalZoomSync tracks fractional carry and exact cross scroll across smooth wheel steps`() {
        val sync = VerticalZoomSyncState(initialZoom = 1.0f)
        var simulatedScroll = 400
        var totalMainRequested = 0f
        var z = 1.0f
        var desiredCross: Float? = null
        repeat(20) {
            val nextZ = z + 0.05f
            val delta = sync.computeMainDelta(
                firstVisibleOffset = simulatedScroll,
                mainCursor = 300f,
                newZoom = nextZ,
            )
            totalMainRequested += delta
            val consumed = kotlin.math.round(delta)
            simulatedScroll += consumed.toInt()
            sync.recordMainConsumed(delta, consumed)

            desiredCross = sync.computeCrossTarget(
                newZoom = nextZ,
                oldZoom = z,
                crossBase = 1000f,
                crossViewport = 1200f,
                currentCrossScroll = desiredCross?.let { kotlin.math.round(it).toInt() } ?: 0,
                pendingCrossTarget = null,
                crossCursor = 700f,
            )
            sync.prevZoom = nextZ
            z = nextZ
        }
        // 总主轴位移与一步直达 2.0x 的理论值（700 * (2 - 1) = 700）接近且无余数泄漏
        assertEquals(700f, (simulatedScroll - 400).toFloat(), 15f)
        // 精确副轴跨过 1200 视口后应连续无跳变，并可随手动拖动同步基准
        kotlin.test.assertNotNull(desiredCross)
        sync.recordCrossScrollObserved(250)
        val afterManualDrag = sync.computeCrossTarget(
            newZoom = 2.1f,
            oldZoom = 2.0f,
            crossBase = 1000f,
            crossViewport = 1200f,
            currentCrossScroll = 350,
            pendingCrossTarget = null,
            crossCursor = 600f,
        )
        kotlin.test.assertNotNull(afterManualDrag)
        kotlin.test.assertTrue(afterManualDrag > 350f)

        // 撞边（consumed == 0）必须立即清零 mainCarryPx
        sync.recordMainConsumed(1.8f, 0f)
        assertEquals(0f, sync.mainCarryPx, 1e-5f)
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

        // 锁定首次锚点并钳制上下限
        val z1 = state.applyDragZoomDelta(+0.5f, Offset(320f, 240f))
        assertEquals(1.7f, z1, 1e-4f)
        assertEquals(Offset(320f, 240f), state.dragAnchor)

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
}
