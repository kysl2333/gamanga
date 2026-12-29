package app.gamanga.desktop.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.core.BossKeyTray
import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.ui.settings.GeneralSettingsSection
import app.gamanga.desktop.ui.settings.LocalSettingsFocus
import app.gamanga.desktop.ui.settings.SettingsCategory
import app.gamanga.desktop.ui.settings.SettingsCollapsibleCard
import app.gamanga.desktop.ui.settings.SettingsContentFrame
import app.gamanga.desktop.ui.settings.SettingsFocusTarget
import app.gamanga.desktop.ui.settings.SettingsRow
import app.gamanga.desktop.ui.settings.SettingsSearchIndex
import app.gamanga.desktop.ui.settings.SettingsSearchItem
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 设置页交互契约测试（9 项 4 组左侧导航、行级全文搜索跳转、可折叠卡片与 `?` 帮助图标）。
 */
class SettingsUiTest {

    @get:Rule val rule = createComposeRule()

    @Test
    fun sidebarSelectionIsImmediateWithoutAnimation() {
        var picked by mutableStateOf(SettingsCategory.BACKUP_SYNC)
        rule.setContent {
            MaterialTheme {
                Box(Modifier.size(900.dp, 720.dp)) {
                    SettingsSidebar(
                        category = picked,
                        query = "",
                        onQuery = {},
                        onSelect = { picked = it },
                    )
                }
            }
        }
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("插件源").performMouseInput { click() }
        rule.runOnIdle { assertEquals(SettingsCategory.PLUGIN_SOURCES, picked) }
        rule.mainClock.autoAdvance = true
        rule.onNodeWithText("插件源").assertIsSelected()
    }

    @Test
    fun pluginSourcesIsPlacedAboveAiExtensionsInExtensionGroup() {
        rule.setContent {
            MaterialTheme {
                Box(Modifier.size(900.dp, 720.dp)) {
                    SettingsSidebar(
                        category = SettingsCategory.GENERAL,
                        query = "",
                        onQuery = {},
                        onSelect = {},
                    )
                }
            }
        }
        val networkTop = rule.onNodeWithText("网络").fetchSemanticsNode().boundsInRoot.top
        val extensionHeaderTop = rule.onNodeWithText("扩展").fetchSemanticsNode().boundsInRoot.top
        val pluginSourcesTop = rule.onNodeWithText("插件源").fetchSemanticsNode().boundsInRoot.top
        val aiExtTop = rule.onNodeWithText("AI 与扩展").fetchSemanticsNode().boundsInRoot.top
        assertTrue(networkTop < extensionHeaderTop, "扩展分组应位于网络下方")
        assertTrue(extensionHeaderTop < pluginSourcesTop, "插件源应位于扩展分组标题下方")
        assertTrue(pluginSourcesTop < aiExtTop, "插件源应位于 AI 与扩展上方")
    }

    @Test
    fun searchShowsRowLevelMatchesAndTriggersJumpCallback() {
        var query by mutableStateOf("")
        var jumped: SettingsSearchItem? = null
        rule.setContent {
            MaterialTheme {
                Box(Modifier.size(900.dp, 720.dp)) {
                    SettingsSidebar(
                        category = SettingsCategory.GENERAL,
                        query = query,
                        onQuery = { query = it },
                        onSelect = {},
                        onSelectSearchItem = { jumped = it },
                    )
                }
            }
        }
        rule.onNode(hasSetTextAction()).performTextInput("超分")
        rule.onNodeWithText("超分辨率").assertExists()
        rule.onNodeWithText("备份与同步").assertDoesNotExist()
        rule.onNodeWithText("超分辨率").performMouseInput { click() }
        rule.runOnIdle {
            val hit = assertNotNull(jumped)
            assertEquals(SettingsCategory.AI_PLUGINS, hit.category)
            assertEquals("plugin.upscale", hit.cardKey)
        }
    }

    @Test
    fun collapsibleCardDefaultsCollapsedAndAutoExpandsOnFocusJump() {
        var focus by mutableStateOf<SettingsFocusTarget?>(null)
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalSettingsFocus provides focus) {
                    Box(Modifier.size(800.dp, 600.dp)) {
                        SettingsCollapsibleCard(
                            title = "测试折叠卡",
                            cardKey = "test.card",
                            summary = "摘要",
                            defaultExpanded = false,
                        ) {
                            Text("内部详情行")
                        }
                    }
                }
            }
        }
        rule.onNodeWithText("测试折叠卡").assertExists()
        rule.onNodeWithText("内部详情行").assertDoesNotExist()

        focus = SettingsFocusTarget(
            category = SettingsCategory.AI_PLUGINS,
            cardKey = "test.card",
            itemId = "test.item",
            nonce = 1,
        )
        rule.waitForIdle()
        rule.onNodeWithText("内部详情行").assertExists()
    }

    @Test
    fun contentIsCenteredWithFixedMaxWidth() {
        rule.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    SettingsContentFrame(rememberScrollState()) {
                        Text("内容")
                    }
                }
            }
        }
        val rootWidthDp = with(rule.density) {
            rule.onRoot().fetchSemanticsNode().boundsInRoot.width.toDp().value
        }
        val leftDp = with(rule.density) {
            rule.onNodeWithText("内容").fetchSemanticsNode().boundsInRoot.left.toDp().value
        }
        val expected = 36f + ((rootWidthDp - 72f - 840f).coerceAtLeast(0f) / 2f)
        assertEquals(expected, leftDp, 2f)
    }

    @Test
    fun emptyShelfOffersRecommendShortcut() {
        var clicked = false
        rule.setContent {
            MaterialTheme {
                Box(Modifier.size(900.dp, 720.dp)) {
                    app.gamanga.desktop.ui.library.EmptyShelf(onOpenRecommend = { clicked = true })
                }
            }
        }
        rule.onNodeWithText("去推荐页看看").assertExists()
        rule.onNodeWithText("推荐页里挑一本，或从书库浏览器挑选放入书架").assertExists()
        rule.onNodeWithText("去推荐页看看").performMouseInput { click() }
        rule.runOnIdle { assertTrue(clicked, "点「去推荐页看看」应触发回调") }
    }

    @Test
    fun rowRendersTitleHelpIconDescriptionAndTrailingControl() {
        rule.setContent {
            MaterialTheme {
                SettingsRow(
                    title = "备份子目录",
                    desc = "Gamanga",
                    help = "留空表示直接放在上面的地址里。",
                ) {
                    Text("控件")
                }
            }
        }
        rule.onNodeWithText("备份子目录").assertExists()
        rule.onNodeWithText("?").assertExists()
        rule.onNodeWithText("Gamanga").assertExists()
        rule.onNodeWithText("控件").assertExists()
        val title = rule.onNodeWithText("备份子目录").fetchSemanticsNode().boundsInRoot
        val control = rule.onNodeWithText("控件").fetchSemanticsNode().boundsInRoot
        assert(control.left > title.right) { "控件应在标题右侧" }
    }

    @Test
    fun sidebarIncludesGeneralAndToggleCloseToTrayUpdatesPref() {
        var picked by mutableStateOf(SettingsCategory.GENERAL)
        rule.setContent {
            MaterialTheme {
                Box(Modifier.size(900.dp, 720.dp)) {
                    SettingsSidebar(
                        category = picked,
                        query = "",
                        onQuery = {},
                        onSelect = { picked = it },
                    )
                }
            }
        }
        rule.onNodeWithText("通用与界面").assertExists().assertIsSelected()
        rule.onNodeWithText("书库浏览器").assertExists()
        rule.onNodeWithText("本地存储").assertExists()
        rule.onNodeWithText("快捷键").performMouseInput { click() }
        rule.runOnIdle { assertEquals(SettingsCategory.READING, picked) }

        if (!BossKeyTray.canUseTray()) return
        val dir = Files.createTempDirectory("gamanga-general-settings")
        val prevCloseToTray = BossKeyTray.closeToTray
        try {
            val db = GamangaDatabaseFactory.create(dir.resolve("test.db"))
            val repo = LibraryRepository(db)
            BossKeyTray.closeToTray = false
            rule.setContent {
                MaterialTheme {
                    Box(Modifier.size(900.dp, 720.dp)) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            GeneralSettingsSection(repository = repo, say = { _, _ -> })
                        }
                    }
                }
            }
            rule.onNodeWithText("搜索和发现作为二级页返回上一页").assertExists()
            rule.onNodeWithText("常驻系统托盘").assertExists()
            rule.onAllNodes(isToggleable()).onLast().performScrollTo().performClick()
            rule.waitForIdle()
            assertTrue(BossKeyTray.closeToTray)
            rule.waitUntil(2_000) { repo.getPref(LibraryRepository.PREF_CLOSE_TO_TRAY) == "1" }
            rule.onAllNodes(isToggleable()).onLast().performScrollTo().performClick()
            rule.waitForIdle()
            assertFalse(BossKeyTray.closeToTray)
            rule.waitUntil(2_000) { repo.getPref(LibraryRepository.PREF_CLOSE_TO_TRAY) == "0" }
        } finally {
            BossKeyTray.closeToTray = prevCloseToTray
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun searchIndexMatchesDecoupledPanelDetectorAndExtensionStorageCard() {
        val panelHits = SettingsSearchIndex.search("分镜")
        val panelHit = assertNotNull(panelHits.firstOrNull { it.cardKey == "plugin.panel_detector" })
        assertEquals(SettingsCategory.AI_PLUGINS, panelHit.category)

        val storageHits = SettingsSearchIndex.search("下载线路")
        val storageHit = assertNotNull(storageHits.firstOrNull { it.cardKey == "plugin.root" })
        assertEquals(SettingsCategory.AI_PLUGINS, storageHit.category)
    }
}
