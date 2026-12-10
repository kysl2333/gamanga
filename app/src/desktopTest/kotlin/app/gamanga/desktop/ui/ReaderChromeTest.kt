package app.gamanga.desktop.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.ui.reader.*
import app.gamanga.desktop.source.SourceChapter
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

class ReaderChromeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun `toolbar animation does not resize reading surface every frame`() {
        val visible = mutableStateOf(true)
        val sizes = mutableListOf<Int>()
        rule.setContent { ReaderViewportMotion(visible.value, false, Modifier.requiredSize(800.dp, 600.dp),
            toolbar = { Box(Modifier.fillMaxWidth().height(48.dp)) },
            progress = { Box(Modifier.fillMaxWidth().height(2.dp).testTag("loading-line")) }) {
            Box(Modifier.fillMaxSize().onSizeChanged { sizes += it.height }.testTag("reading-body"))
        } }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { sizes.clear(); visible.value = false }
        repeat(16) { rule.mainClock.advanceTimeBy(16); rule.waitForIdle() }
        println("reader toolbar content height changes=${sizes.distinct().size} sizes=$sizes")
        assertTrue(sizes.distinct().size <= 2, "工具栏位移不能让漫画每帧重新Fit：$sizes")
    }

    @Test fun `directory keeps its content throughout exit instead of flashing settings`() {
        val open = mutableStateOf(true)
        rule.setContent { ReaderPanelMotion(false, open.value, false,
            settings = { androidx.compose.material3.Text("阅读方式") },
            chapters = { androidx.compose.material3.Text("目录内容") }) }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { open.value = false }
        rule.mainClock.advanceTimeBy(48)
        rule.onNodeWithText("阅读方式").assertDoesNotExist()
        rule.onNodeWithText("目录内容").assertExists()
        rule.mainClock.advanceTimeBy(240)
        rule.onNodeWithText("目录内容").assertDoesNotExist()
    }

    @Test fun `loading line and reading surface move together through intermediate frames`() {
        val visible = mutableStateOf(true)
        rule.setContent { ReaderViewportMotion(visible.value, false, Modifier.requiredSize(800.dp, 600.dp),
            toolbar = { Box(Modifier.fillMaxWidth().height(48.dp)) },
            progress = { Box(Modifier.fillMaxWidth().height(2.dp).testTag("loading-line")) }) {
            Box(Modifier.fillMaxSize().testTag("reading-body"))
        } }
        val before = rule.onNodeWithTag("loading-line").fetchSemanticsNode().boundsInRoot.top
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { visible.value = false }
        rule.mainClock.advanceTimeBy(80)
        val line = rule.onNodeWithTag("loading-line").fetchSemanticsNode().boundsInRoot
        val body = rule.onNodeWithTag("reading-body").fetchSemanticsNode().boundsInRoot
        assertTrue(line.top > 0f && line.top < before, "加载条应处于中间位置：$line")
        assertTrue(kotlin.math.abs(line.bottom - body.top) < 2f, "加载条与漫画顶部应同步：$line / $body")
    }

    @Test fun `close control is rightmost and directory selects current chapter`() {
        var selected = -1
        rule.setContent { MaterialTheme { Column(Modifier.width(800.dp)) {
            ReaderBar("书名", "第一话", 0, 1000, 0, 10, {}, {}, {})
            ReaderChapterPanel((0..999).map { SourceChapter("$it", "第${it + 1}话", it) }, 700, { selected = it })
        } } }
        val close = rule.onNodeWithContentDescription("关闭阅读器").fetchSemanticsNode().boundsInRoot
        val browser = rule.onNodeWithContentDescription("在浏览器查看").fetchSemanticsNode().boundsInRoot
        assertTrue(close.left > browser.right)
        rule.onNodeWithTag("reader-chapter-700").performSemanticsAction(SemanticsActions.OnClick) { it() }
        assertEquals(700, selected)
        rule.onAllNodesWithText("第1话").assertCountEquals(0)
    }

    @Test fun `settings panel hides mode-irrelevant options and avoids bottom gap`() {
        var settings by mutableStateOf(ReaderSettings(mode = ReaderMode.VERTICAL))
        rule.setContent {
            MaterialTheme {
                Box(Modifier.requiredSize(800.dp, 800.dp)) {
                    ReaderSettingsPanel(settings = settings, onSettings = { settings = it })
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("条漫衔接").assertExists()
        rule.onNodeWithText("自动滚动").assertExists()
        rule.onNodeWithText("护眼灰").assertExists()
        rule.onNodeWithText("纯黑").assertExists()
        rule.onNodeWithText("暖纸").assertExists()
        rule.onNodeWithText("白色").assertExists()
        rule.onAllNodesWithText("翻页方向").assertCountEquals(0)
        rule.onAllNodesWithText("首页单页").assertCountEquals(0)
        rule.onAllNodesWithText("深灰").assertCountEquals(0)
        val verticalHeight = rule.onNodeWithTag("reader-settings-panel").fetchSemanticsNode().boundsInRoot.height
        val maxThreshold = with(rule.density) { 580.dp.toPx() }
        assertTrue(verticalHeight < maxThreshold, "面板高度不应撑满空白上限：height=$verticalHeight max=$maxThreshold")

        rule.runOnIdle { settings = settings.copy(mode = ReaderMode.SINGLE) }
        rule.waitForIdle()
        rule.onNodeWithText("翻页方向").assertExists()
        rule.onAllNodesWithText("首页单页").assertCountEquals(0)
        rule.onAllNodesWithText("条漫衔接").assertCountEquals(0)
        rule.onAllNodesWithText("自动滚动").assertCountEquals(0)

        rule.runOnIdle { settings = settings.copy(mode = ReaderMode.DOUBLE) }
        rule.waitForIdle()
        rule.onNodeWithText("翻页方向").assertExists()
        rule.onNodeWithText("首页单页").assertExists()
        rule.onAllNodesWithText("条漫衔接").assertCountEquals(0)
        rule.onAllNodesWithText("自动滚动").assertCountEquals(0)
    }

    @Test fun `chapter panel switches to bookmarks tab and seek bar renders cached page count`() {
        val chapters = listOf(SourceChapter("c1", "第 1 话", 0))
        val bookmarks = listOf(
            LibraryRepository.BookmarkEntry("b1", "m1", "c1", "第 1 话", 4, "", 100L)
        )
        val pages = List(10) { i -> PageImage("http://127.0.0.1:1/p$i.jpg") }
        var jumpedBookmark: LibraryRepository.BookmarkEntry? = null
        var soughtPage = -1

        rule.setContent {
            MaterialTheme {
                Column(Modifier.width(500.dp)) {
                    ReaderChapterPanel(
                        chapters = chapters,
                        currentIndex = 0,
                        onSelect = {},
                        bookmarks = bookmarks,
                        onSelectBookmark = { jumpedBookmark = it },
                    )
                    ReaderSeekBar(
                        currentPage = 2,
                        pages = pages,
                        mode = ReaderMode.SINGLE,
                        onSeekPage = { soughtPage = it },
                    )
                }
            }
        }
        rule.onNodeWithText("书签 (1)").performMouseInput { click() }
        rule.onNodeWithTag("reader-bookmark-4").assertExists().performMouseInput { click() }
        rule.runOnIdle { assertEquals("b1", jumpedBookmark?.id) }
        rule.onNodeWithTag("reader-seek-bar").assertExists()
        rule.onNodeWithText("3/10").assertExists()
        assertEquals(-1, soughtPage)
    }

    @Test fun `reader bar keeps compact height with long chapter name and seek preview omits uncached box`() {
        val pages = List(20) { i -> PageImage("http://127.0.0.1:1/uncached-$i.jpg") }
        rule.setContent {
            MaterialTheme {
                Column(Modifier.width(960.dp).height(300.dp), verticalArrangement = Arrangement.SpaceBetween) {
                    Box(Modifier.testTag("reader-bar-wrap")) {
                        ReaderBar(
                            title = "[CG 1280x720 720p] 超级无敌非常长的测试本地文件夹标题_2026_v2",
                            chapterName = "[CG 1280x720 720p] 超长章节名称文件夹示例(1)_第一卷",
                            index = 0,
                            total = 12,
                            page = 1221,
                            pageCount = 1614,
                            onJumpPage = {},
                            onBrowser = {},
                            onClose = {},
                            showBrowser = false,
                        )
                    }
                    ReaderSeekBar(
                        currentPage = 0,
                        pages = pages,
                        mode = ReaderMode.VERTICAL,
                        onSeekPage = {},
                    )
                }
            }
        }
        rule.waitForIdle()
        val barBounds = rule.onNodeWithTag("reader-bar-wrap").fetchSemanticsNode().boundsInRoot
        val maxHeightPx = with(rule.density) { 54.dp.toPx() }
        assertTrue(barBounds.height <= maxHeightPx, "超长标题/章名不应撑高阅读器顶栏：${barBounds.height} > $maxHeightPx")

        val seekBar = rule.onNodeWithTag("reader-seek-bar")
        seekBar.performMouseInput {
            moveTo(androidx.compose.ui.geometry.Offset(width * 0.4f, height * 0.5f))
        }
        rule.waitForIdle()
        rule.onNodeWithTag("reader-seek-preview").assertExists()
        rule.onAllNodesWithText("未缓存").assertCountEquals(0)
    }
}
