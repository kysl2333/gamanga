package app.gamanga.desktop.source

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import app.gamanga.desktop.core.AppModeSettings
import app.gamanga.desktop.core.shouldWarmUpBrowserOnStartup
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.ui.search.GlobalSearchPane
import org.junit.Rule
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceNeutralityAndJcefTest {

    @get:Rule
    val composeRule = createComposeRule()

    @AfterTest
    fun cleanup() {
        SourceRegistry.clearDynamicForTest()
    }

    @Test
    fun noBuiltInOnlineSourcesAndBrowserWarmUpIsGatedByCapability() {
        assertTrue(SourceId.ALL_KNOWN_BUILTINS.all { it.isSystemBuiltIn })
        assertFalse(SourceRegistry.allRemoteAdapters().any { !it.id.isSelfHosted && !it.id.isPlugin })
        assertFalse(SourceRegistry.hasBrowserRequiredSource())

        assertFalse(shouldWarmUpBrowserOnStartup(AppModeSettings(pureLocalMode = false), hasBrowserRequiredSource = false))
        assertFalse(shouldWarmUpBrowserOnStartup(AppModeSettings(pureLocalMode = true), hasBrowserRequiredSource = true))
        assertTrue(shouldWarmUpBrowserOnStartup(AppModeSettings(pureLocalMode = false), hasBrowserRequiredSource = true))

        val browserPluginId = SourceId.plugin("browser_demo")
        SourceRegistry.registerDynamic(
            object : SourceAdapter {
                override val id: SourceId = browserPluginId
                override val displayName: String = "浏览器插件"
                override val capabilities: SourceCapabilities = SourceCapabilities(
                    supportsLogin = true,
                    browser = SourceBrowserPolicy(
                        requiresBrowser = true,
                        allowedDomains = setOf("demo.example"),
                    ),
                )

                override fun loginWebUrl(): String = "https://demo.example/login"
                override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> = emptyList()
                override suspend fun detail(mangaId: String): SourceManga? = null
                override suspend fun chapters(mangaId: String): List<SourceChapter> = emptyList()
                override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
            }
        )

        assertTrue(SourceRegistry.hasBrowserRequiredSource())
        assertEquals("https://demo.example/login", SourceRegistry.loginUrlFor(browserPluginId))
        assertNull(SourceRegistry.loginUrlFor(SourceId.LOCAL))
    }

    @Test
    fun globalSearchPaneShowsNeutralEmptySourcesCardWhenNoRemoteSourcesAvailable() {
        composeRule.setContent {
            GlobalSearchPane(
                query = "test",
                shelfHits = emptyList(),
                sourceTypes = emptyList(),
                sourceStates = emptyMap(),
                onOpenShelf = {},
                onOpenSource = { _, _ -> },
                onOpenBrowser = { _, _ -> },
                onOpenLocalLibrary = {},
                onOpenSourceSettings = {},
            )
        }
        composeRule.onNodeWithTag("global-search-empty-sources").assertIsDisplayed()
    }
}
