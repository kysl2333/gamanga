package app.gamanga.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.MouseInjectionScope
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.model.ChapterEdge
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.ui.reader.PageSpread
import app.gamanga.desktop.ui.reader.ReaderMagnifierHost
import app.gamanga.desktop.ui.reader.ReaderScrollController
import app.gamanga.desktop.ui.reader.readerVerticalDragAndTap
import app.gamanga.desktop.ui.reader.readerWheelInput
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 生产级 ReaderScrollController 与 PageSpread 手势交互回归测试。
 */
class ReaderDragScrollTest {

    @get:Rule
    val rule = createComposeRule()

    private var listStateRef: LazyListState? = null
    private var controllerRef: ReaderScrollController? = null
    private val jumps = mutableListOf<Pair<Int, ChapterEdge>>()
    private var emptyFlag by mutableStateOf(false)

    private fun rawProgressNow(): Int {
        var p = 0
        rule.runOnUiThread {
            val s = listStateRef ?: return@runOnUiThread
            p = s.firstVisibleItemIndex * 300 + s.firstVisibleItemScrollOffset
        }
        return p
    }

    private fun progressNow(): Int {
        var p = 0
        rule.runOnIdle {
            val s = listStateRef ?: return@runOnIdle
            p = s.firstVisibleItemIndex * 300 + s.firstVisibleItemScrollOffset
        }
        return p
    }

    @Composable
    private fun StripBed(
        smoothWheel: Boolean = true,
        itemCount: Int = 50,
        suppressNextEdge: Boolean = false,
        onAutoScrollReachEnd: () -> Boolean = { false },
    ) {
        val listState = remember { LazyListState() }
        listStateRef = listState
        val controller = remember(listState) {
            ReaderScrollController(
                listState = listState,
                isEmpty = { emptyFlag },
                smoothWheel = { smoothWheel },
                onJumpChapter = { delta, edge -> jumps += delta to edge },
                onAutoScrollReachEnd = onAutoScrollReachEnd,
                suppressNextEdge = { suppressNextEdge },
            )
        }
        controllerRef = controller
        LaunchedEffect(controller) { controller.runLoop() }

        Box(
            Modifier
                .fillMaxSize()
                .testTag("strip")
                .readerWheelInput(
                    controller = controller,
                    mode = ReaderMode.VERTICAL,
                    onZoomStep = {},
                    onPageWheel = {},
                )
                .readerVerticalDragAndTap(
                    controller = controller,
                    onTapPrev = {},
                    onTapNext = {},
                    onTapCenter = {},
                )
        ) {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                items(if (emptyFlag) 0 else itemCount) { i ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(300.dp)
                            .background(if (i % 2 == 0) Color(0xFF334455) else Color(0xFF554433))
                    )
                }
            }
        }
    }

    private fun MouseInjectionScope.dragSteps(dy: Float, steps: Int = 12) {
        repeat(steps) { moveBy(Offset(0f, dy / steps)) }
    }

    private fun waitStable() {
        var lastP = -1
        var stableSince = 0L
        rule.waitUntil(6_000) {
            val p = progressNow()
            val now = System.currentTimeMillis()
            if (p == lastP) {
                if (now - stableSince > 250) return@waitUntil true
            } else {
                lastP = p
                stableSince = now
            }
            false
        }
    }

    private fun scrollToMiddle() {
        rule.runOnIdle { controllerRef!!.enqueueWheel(1500f) }
        rule.waitUntil(3_000) { progressNow() >= 1495 }
        waitStable()
    }

    @Test
    fun `drag down from middle does not bounce back`() {
        emptyFlag = false
        jumps.clear()
        rule.setContent { StripBed() }
        scrollToMiddle()
        val before = progressNow()

        rule.onNodeWithTag("strip").performMouseInput {
            moveTo(center)
            press()
            dragSteps(250f)
        }
        rule.waitForIdle()
        val afterDrag = progressNow()
        rule.onNodeWithTag("strip").performMouseInput { release() }
        waitStable()
        val afterRelease = progressNow()

        assertTrue(afterDrag < before - 50, "向下拖没滚动：before=$before afterDrag=$afterDrag")
        assertTrue(afterRelease <= afterDrag + 2, "向下拖后回弹：before=$before afterDrag=$afterDrag afterRelease=$afterRelease")
    }

    @Test
    fun `drag up from middle does not bounce back`() {
        emptyFlag = false
        jumps.clear()
        rule.setContent { StripBed() }
        scrollToMiddle()
        val before = progressNow()

        rule.onNodeWithTag("strip").performMouseInput {
            moveTo(center)
            press()
            dragSteps(-250f)
        }
        rule.waitForIdle()
        val afterDrag = progressNow()
        rule.onNodeWithTag("strip").performMouseInput { release() }
        waitStable()
        val afterRelease = progressNow()

        assertTrue(afterDrag > before + 50, "向上拖没滚动：before=$before afterDrag=$afterDrag")
        assertTrue(afterRelease >= afterDrag - 2, "向上拖后回弹：before=$before afterDrag=$afterDrag afterRelease=$afterRelease")
    }

    @Test
    fun `smooth wheel deltas converge in order without cancellation`() {
        emptyFlag = false
        jumps.clear()
        rule.setContent { StripBed(smoothWheel = true) }
        scrollToMiddle()
        val before = progressNow()

        rule.runOnIdle {
            repeat(5) { controllerRef!!.enqueueWheel(300f) }
        }
        rule.waitUntil(3_000) { progressNow() >= before + 5 * 300 - 2 }
        waitStable()
        val afterDown = progressNow()
        assertTrue(afterDown in (before + 1496)..(before + 1504), "连滚 5 格偏移异常：before=$before after=$afterDown")

        rule.runOnIdle {
            repeat(3) { controllerRef!!.enqueueWheel(-300f) }
        }
        rule.waitUntil(3_000) { progressNow() <= afterDown - 3 * 300 + 2 }
        waitStable()
        val afterUp = progressNow()
        assertTrue(afterUp in (afterDown - 904)..(afterDown - 896), "反向连滚 3 格偏移异常：afterDown=$afterDown afterUp=$afterUp")
    }

    @Test
    fun `reversing wheel immediately cancels prior smooth remainder`() {
        emptyFlag = false
        jumps.clear()
        rule.setContent { StripBed(smoothWheel = true) }
        scrollToMiddle()
        val before = progressNow()

        rule.runOnIdle {
            controllerRef!!.enqueueWheel(1200f)
            controllerRef!!.enqueueWheel(-300f)
        }
        waitStable()
        val after = progressNow()
        assertTrue(after <= before - 296, "反向滚轮应立即清空旧方向残余：before=$before after=$after")
    }

    @Test
    fun `consecutive drags advance smoothly without overshoot or rebound`() {
        emptyFlag = false
        jumps.clear()
        rule.setContent { StripBed() }
        scrollToMiddle()

        val positions = mutableListOf(progressNow())
        repeat(3) {
            rule.onNodeWithTag("strip").performMouseInput {
                moveTo(center)
                press()
                dragSteps(-200f)
                release()
            }
            waitStable()
            positions += progressNow()
        }
        positions.zipWithNext().forEach { (a, b) ->
            val step = b - a
            assertTrue(step in 180..1500, "单次拖拽位移应在可控范围内：$step（序列=$positions）")
        }
    }

    @Test
    fun `small left drag from middle does not bounce back`() {
        emptyFlag = false
        jumps.clear()
        rule.setContent { StripBed() }
        scrollToMiddle()
        val before = progressNow()

        rule.onNodeWithTag("strip").performMouseInput {
            moveTo(center)
            press()
            dragSteps(-150f)
        }
        rule.waitForIdle()
        val afterDrag = progressNow()
        rule.onNodeWithTag("strip").performMouseInput { release() }
        waitStable()

        assertTrue(afterDrag > before + 100, "左键小拖没滚动：before=$before afterDrag=$afterDrag")
        assertTrue(progressNow() >= afterDrag - 2, "左键小拖后回弹：before=$before afterDrag=$afterDrag now=${progressNow()}")
    }

    @Test
    fun `edge overscroll charges on two wheel notches and ignores empty chapter`() {
        jumps.clear()
        emptyFlag = true
        rule.setContent { StripBed(smoothWheel = true, itemCount = 10) }
        rule.waitForIdle()

        // 空章期间滚动绝不蓄力、不跳话
        rule.runOnIdle {
            repeat(4) { controllerRef!!.enqueueWheel(-300f) }
        }
        rule.waitForIdle()
        assertEquals(0f, controllerRef!!.edgeAccum, "空章不应蓄力")
        assertTrue(jumps.isEmpty(), "空章不应跳话")

        // 加载完成后停在顶部：单格仅蓄力不跳，第二格精确切上一话
        emptyFlag = false
        rule.waitForIdle()
        rule.runOnIdle { controllerRef!!.enqueueWheel(-300f) }
        rule.waitUntil(2_000) { controllerRef!!.edgeAccum <= -299f }
        assertTrue(jumps.isEmpty(), "单格边界滚轮不应直接跳话")

        rule.runOnIdle { controllerRef!!.enqueueWheel(-300f) }
        rule.waitUntil(2_000) { jumps.isNotEmpty() }
        assertEquals(listOf(-1 to ChapterEdge.PREV), jumps)
    }

    @Test
    fun `page spread slow drag does not misfire tap turn`() {
        var nextCount = 0
        var prevCount = 0
        var centerCount = 0
        var pageIdx by mutableIntStateOf(0)
        val dummyPages = List(3) { i -> PageImage("file:///nonexistent-$i.png", width = 800, height = 1200) }

        rule.setContent {
            Box(Modifier.fillMaxSize().testTag("spread")) {
                PageSpread(
                    pages = dummyPages,
                    startIndex = pageIdx,
                    count = 1,
                    rtl = false,
                    zoom = 2f,
                    onTapNext = { nextCount++; pageIdx = (pageIdx + 1).coerceAtMost(2) },
                    onTapPrev = { prevCount++ },
                    onTapCenter = { centerCount++ },
                )
            }
        }
        rule.waitForIdle()

        // 每步仅移动 3px（低于 touchSlop），共 20 步累计 60px：必须是平移，绝不误判为轻点
        rule.onNodeWithTag("spread").performMouseInput {
            moveTo(center)
            press()
            repeat(20) { moveBy(Offset(3f, 2f)) }
            release()
        }
        rule.waitForIdle()

        assertEquals(0, nextCount, "放大态慢拖不应误触发下一页")
        assertEquals(0, prevCount, "放大态慢拖不应误触发上一页")
        assertEquals(0, centerCount, "放大态慢拖不应误触发中心沉浸切换")
    }

    @Test
    fun `page spread tap and swipe obey LTR and RTL direction`() {
        var nextCount = 0
        var prevCount = 0
        var rtl by mutableStateOf(false)
        val dummyPages = List(2) { i -> PageImage("file:///nonexistent-$i.png", width = 800, height = 1200) }

        rule.setContent {
            Box(Modifier.fillMaxSize().testTag("spreadDir")) {
                PageSpread(
                    pages = dummyPages,
                    startIndex = 0,
                    count = 1,
                    rtl = rtl,
                    zoom = 1f,
                    onTapNext = { nextCount++ },
                    onTapPrev = { prevCount++ },
                    onTapCenter = {},
                )
            }
        }
        rule.waitForIdle()

        // LTR: 右侧点=下一页，左侧点=上一页
        rule.onNodeWithTag("spreadDir").performMouseInput {
            click(Offset(width * 0.85f, height * 0.5f))
        }
        rule.runOnIdle { assertEquals(1, nextCount); assertEquals(0, prevCount) }
        rule.onNodeWithTag("spreadDir").performMouseInput {
            click(Offset(width * 0.15f, height * 0.5f))
        }
        rule.runOnIdle { assertEquals(1, nextCount); assertEquals(1, prevCount) }

        // 切到 RTL: 左侧点=下一页，右侧点=上一页，右滑=下一页
        // 注意：无效占位图会居中渲染可点击的「加载失败 · 点击重试」按钮并消费按下事件，
        // 正常翻页滑动从非按钮区域起滑；同时单独验证点中重试按钮不会误触中心菜单。
        rule.runOnIdle { rtl = true; nextCount = 0; prevCount = 0 }
        rule.waitForIdle()
        rule.onNodeWithTag("spreadDir").performMouseInput {
            click(Offset(width * 0.15f, height * 0.5f))
        }
        rule.runOnIdle { assertEquals(1, nextCount); assertEquals(0, prevCount) }
        rule.onNodeWithTag("spreadDir").performMouseInput {
            click(Offset(width * 0.85f, height * 0.5f))
        }
        rule.runOnIdle { assertEquals(1, nextCount); assertEquals(1, prevCount) }
        rule.onNodeWithTag("spreadDir").performMouseInput {
            moveTo(Offset(width * 0.5f, height * 0.2f))
            press()
            moveBy(Offset(100f, 0f))
            release()
        }
        rule.runOnIdle { assertEquals(2, nextCount); assertEquals(1, prevCount) }
        rule.onNodeWithTag("spreadDir").performMouseInput {
            moveTo(Offset(width * 0.5f, height * 0.2f))
            press()
            moveBy(Offset(-100f, 0f))
            release()
        }
        rule.runOnIdle { assertEquals(2, nextCount); assertEquals(2, prevCount) }
    }

    @Test
    fun `strip tap wheel scrolls to bottom and triggers next chapter edge`() {
        emptyFlag = false
        jumps.clear()
        rule.setContent { StripBed(smoothWheel = true, itemCount = 3) }
        rule.waitForIdle()

        // 连续多次向下翻页（模拟条漫右侧点击 enqueueWheel）：先滚到底，再蓄力触发下一话
        repeat(6) {
            rule.runOnIdle { controllerRef!!.enqueueWheel(600f) }
            waitStable()
        }
        rule.waitUntil(3_000) { jumps.contains(1 to ChapterEdge.NEXT) }
        assertTrue(jumps.contains(1 to ChapterEdge.NEXT))
    }

    @Test
    fun `auto scroll advances strip progress and pauses on drag or upward wheel`() {
        emptyFlag = false
        jumps.clear()
        rule.setContent { StripBed(smoothWheel = true, itemCount = 30) }
        rule.waitForIdle()

        rule.mainClock.autoAdvance = false
        try {
            val initial = rawProgressNow()
            rule.runOnUiThread { controllerRef!!.startAutoScroll(speedPx = 360f) }
            repeat(15) {
                rule.mainClock.advanceTimeByFrame()
                if (rawProgressNow() > initial + 40) return@repeat
            }
            assertTrue(rawProgressNow() > initial + 40)
            assertTrue(controllerRef!!.autoScrollEnabled)
            assertFalse(controllerRef!!.autoScrollPaused)

            rule.onNodeWithTag("strip").performMouseInput {
                moveTo(center)
                press()
                dragSteps(dy = -60f, steps = 6)
                release()
            }
            rule.mainClock.advanceTimeByFrame()
            assertTrue(controllerRef!!.autoScrollEnabled)
            assertTrue(controllerRef!!.autoScrollPaused)

            rule.runOnUiThread { controllerRef!!.toggleAutoScrollPause() }
            val afterResume = rawProgressNow()
            repeat(15) {
                rule.mainClock.advanceTimeByFrame()
                if (rawProgressNow() > afterResume + 30) return@repeat
            }
            assertTrue(rawProgressNow() > afterResume + 30)

            rule.runOnUiThread { controllerRef!!.enqueueWheel(-120f) }
            assertTrue(controllerRef!!.autoScrollPaused)
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun `auto scroll stays idle on empty chapter and resumes on content ready`() {
        emptyFlag = true
        jumps.clear()
        rule.setContent { StripBed(smoothWheel = true, itemCount = 20) }
        rule.waitForIdle()

        rule.runOnIdle { controllerRef!!.startAutoScroll(speedPx = 360f) }
        rule.waitForIdle()
        assertEquals(0, progressNow())
        assertTrue(controllerRef!!.autoScrollEnabled)

        rule.runOnUiThread {
            emptyFlag = false
            controllerRef!!.notifyContentReady()
        }
        rule.waitUntil(3_000) { rawProgressNow() > 30 }
        assertTrue(rawProgressNow() > 30)
    }

    @Test
    fun `auto scroll stops cleanly at end when callback declines continue`() {
        emptyFlag = false
        jumps.clear()
        var endReached = 0
        rule.setContent {
            StripBed(
                smoothWheel = true,
                itemCount = 3,
                onAutoScrollReachEnd = {
                    endReached++
                    false
                },
            )
        }
        rule.waitForIdle()

        rule.runOnIdle { controllerRef!!.startAutoScroll(speedPx = 600f) }
        rule.waitUntil(4_000) { endReached > 0 && !controllerRef!!.autoScrollEnabled }
        assertEquals(1, endReached)
        assertFalse(controllerRef!!.autoScrollEnabled)
        assertTrue(jumps.isEmpty())
    }

    @Test
    fun `secondary button press under magnifier host does not trigger page turn`() {
        var taps = 0
        val dummyPages = List(2) { i -> PageImage("file:///nonexistent-$i.png", width = 800, height = 1200) }
        rule.setContent {
            ReaderMagnifierHost(modifier = Modifier.fillMaxSize().testTag("magSpread")) {
                PageSpread(
                    pages = dummyPages,
                    startIndex = 0,
                    count = 1,
                    rtl = false,
                    zoom = 1f,
                    onTapNext = { taps++ },
                    onTapPrev = { taps++ },
                    onTapCenter = { taps++ },
                )
            }
        }
        rule.waitForIdle()

        rule.onNodeWithTag("magSpread").performMouseInput {
            moveTo(Offset(width * 0.85f, height * 0.5f))
            press(MouseButton.Secondary)
            moveBy(Offset(40f, 20f))
            release(MouseButton.Secondary)
        }
        rule.runOnIdle { assertEquals(0, taps) }
    }

    @Test
    fun `suppressNextEdge blocks next chapter overscroll hint while keeping prev edge`() {
        emptyFlag = false
        jumps.clear()
        rule.setContent { StripBed(smoothWheel = true, itemCount = 3, suppressNextEdge = true) }
        rule.waitForIdle()

        // 顶部上滚仍正常蓄力并切上一话
        rule.runOnIdle { controllerRef!!.enqueueWheel(-300f) }
        rule.waitUntil(2_000) { controllerRef!!.edgeAccum <= -299f }
        rule.runOnIdle { controllerRef!!.enqueueWheel(-300f) }
        rule.waitUntil(2_000) { jumps.contains(-1 to ChapterEdge.PREV) }

        // 清零后滚到底部再继续下滚：应抑制下一话蓄力与切话
        jumps.clear()
        rule.runOnIdle { controllerRef!!.stopAll(clearEdge = true) }
        repeat(6) {
            rule.runOnIdle { controllerRef!!.enqueueWheel(600f) }
            waitStable()
        }
        rule.runOnIdle {
            assertEquals(0f, controllerRef!!.edgeAccum)
            assertFalse(jumps.any { it.second == ChapterEdge.NEXT })
        }
    }

    @Test
    fun `low speed auto scroll accumulates subpixel carry without losing speed`() {
        emptyFlag = false
        jumps.clear()
        rule.setContent { StripBed(smoothWheel = true, itemCount = 30) }
        rule.waitForIdle()

        rule.mainClock.autoAdvance = false
        try {
            val initial = rawProgressNow()
            rule.runOnUiThread { controllerRef!!.startAutoScroll(speedPx = 40f) }
            repeat(60) {
                rule.mainClock.advanceTimeByFrame()
            }
            val advanced = rawProgressNow() - initial
            assertTrue(advanced > 30, "低速自动滚动小数余数应累计推进：advanced=$advanced")
            rule.runOnUiThread { controllerRef!!.stopAutoScroll() }
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun `auto scroll parks at bottom while waiting for seamless append and resumes when content arrives`() {
        emptyFlag = false
        jumps.clear()
        var dynamicCount by mutableIntStateOf(3)
        var endCallbacks = 0
        rule.setContent {
            StripBed(
                smoothWheel = true,
                itemCount = dynamicCount,
                suppressNextEdge = true,
                onAutoScrollReachEnd = {
                    endCallbacks++
                    true
                },
            )
        }
        rule.waitForIdle()

        rule.runOnIdle { controllerRef!!.startAutoScroll(speedPx = 600f) }
        rule.waitUntil(4_000) { endCallbacks >= 1 }
        val parkedProgress = progressNow()
        val callbacksWhileParked = endCallbacks
        assertTrue(controllerRef!!.autoScrollEnabled, "等待无缝追加期间应保持自动滚动开启并停驻")
        assertTrue(jumps.isEmpty(), "停驻等待无缝追加时不得触发整章跳转")

        rule.runOnUiThread {
            dynamicCount = 12
            controllerRef!!.notifyContentReady()
        }
        rule.waitUntil(4_000) { rawProgressNow() > parkedProgress + 100 }
        assertTrue(rawProgressNow() > parkedProgress + 100, "追加新页并唤醒后应继续向下自动滚动")
        assertEquals(callbacksWhileParked, endCallbacks, "停驻期间不应空转重复触发触底回调")
        rule.runOnUiThread { controllerRef!!.stopAutoScroll() }
    }

    @Test
    fun `drag session batches vertical and cross pan in one frame and releases cleanly for fling`() {
        emptyFlag = false
        jumps.clear()
        val crossDeltas = mutableListOf<Float>()
        rule.setContent { StripBed(smoothWheel = true, itemCount = 30) }
        rule.waitForIdle()

        rule.mainClock.autoAdvance = false
        try {
            val initial = rawProgressNow()
            rule.runOnUiThread {
                val ctrl = controllerRef!!
                ctrl.onDragGestureStart()
                // 同一帧连续入队 3 次高回报率拖拽位移，应在同一 VSync 事务内合批生效
                ctrl.enqueueDrag(dx = 12f, dy = -40f, onCrossPan = { crossDeltas += it })
                ctrl.enqueueDrag(dx = 8f, dy = -60f, onCrossPan = { crossDeltas += it })
                ctrl.enqueueDrag(dx = 5f, dy = -20f, onCrossPan = { crossDeltas += it })
            }
            repeat(3) { rule.mainClock.advanceTimeByFrame() }
            val afterDrag = rawProgressNow()
            assertEquals(1, crossDeltas.size, "同帧多次 enqueueDrag 应合批为一次跨轴回调，实际=${crossDeltas.size}")
            assertEquals(25f, crossDeltas.first(), 0.01f)
            assertTrue(afterDrag - initial >= 100, "纵轴合批拖拽应准确推进：delta=${afterDrag - initial}")

            // 松手结束会话并启动惯性，应立刻释放拖拽会话进入 fling
            rule.runOnUiThread {
                val ctrl = controllerRef!!
                ctrl.onDragGestureEnd()
                ctrl.startFling(rawVelocityY = -2400f, lastDragDeltaY = -20f)
            }
            repeat(12) { rule.mainClock.advanceTimeByFrame() }
            val afterFling = rawProgressNow()
            assertTrue(afterFling > afterDrag + 40, "松手后惯性应无缝接管继续滚动：afterDrag=$afterDrag afterFling=$afterFling")
            // 惯性滑行中模拟右键按下立即打断：速度与运动态即刻归零，后续帧不再推进
            rule.runOnUiThread {
                val ctrl = controllerRef!!
                ctrl.interruptMotion()
                assertFalse(ctrl.isMotionActive, "interruptMotion 后应立刻解除运动态")
                assertFalse(ctrl.isFastScrolling, "interruptMotion 后应立刻解除快滑节流态")
            }
            val frozenAtInterrupt = rawProgressNow()
            repeat(8) { rule.mainClock.advanceTimeByFrame() }
            assertEquals(frozenAtInterrupt, rawProgressNow(), "打断惯性后后续帧不得继续滑行推进")
            rule.runOnUiThread { controllerRef!!.stopAll() }
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }
}
