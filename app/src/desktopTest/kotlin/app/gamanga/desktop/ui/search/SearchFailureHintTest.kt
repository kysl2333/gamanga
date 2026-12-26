package app.gamanga.desktop.ui.search

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.data.SourceSearchState
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.SourceRegistry
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 浏览页「连接失败」的二次提示只在**网络类失败**时给（ * 失败不能只甩一句红字，要说明可能需要开代理）。
 *
 * 判据必须收紧：把解析错、404 也说成"网络问题，开代理"是误导。
 */
class SearchFailureHintTest {

    @get:Rule val rule = createComposeRule()

    @Test fun connectionProblemsSuggestProxy() {
        listOf(
            "HTTP connect timed out",
            "连接失败：Connection refused",
            "Unknown host: api.example.com",
            "java.net.SocketTimeoutException: Read timed out",
            "SSL handshake aborted",
            "Connection reset by peer",
        ).forEach { assertTrue(looksLikeNetworkFailure(it), "应判为网络类：$it") }
    }

    @Test fun parseAndHttpErrorsDoNotBlameTheNetwork() {
        listOf(
            "解析失败：Unexpected JSON token",
            "HTTP 404 Not Found",
            "站点返回空列表",
            "登录状态已失效",
        ).forEach { assertFalse(looksLikeNetworkFailure(it), "不该判成网络类：$it") }
    }

    @Test fun sourceRefreshButtonIsLeftOfBrowserAndTriggersSingleSourceRefresh() {
        val sourceId = SourceId("test_refresh_src")
        val stubAdapter = object : SourceAdapter {
            override val id: SourceId = sourceId
            override val displayName: String = "Test Refresh Source"
            override fun searchWebUrl(keyword: String): String = "https://example.org/search?q=$keyword"
            override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> = emptyList()
            override suspend fun detail(mangaId: String): SourceManga? = null
            override suspend fun chapters(mangaId: String): List<SourceChapter> = emptyList()
            override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
        }
        SourceRegistry.registerDynamic(stubAdapter)
        try {
            var refreshCount = 0
            var refreshedId: SourceId? = null
            var state by mutableStateOf<SourceSearchState>(
                SourceSearchState.Failed("Invalid status: 404", elapsedMs = 10L),
            )
            rule.setContent {
                MaterialTheme {
                    Box(Modifier.size(860.dp, 620.dp)) {
                        GlobalSearchPane(
                            query = "demo",
                            shelfHits = emptyList(),
                            sourceTypes = listOf(sourceId),
                            sourceStates = mapOf(sourceId to state),
                            onOpenShelf = {},
                            onOpenSource = { _, _ -> },
                            onOpenBrowser = { _, _ -> },
                            onRefreshSource = {
                                refreshCount++
                                refreshedId = it
                            },
                        )
                    }
                }
            }
            val refreshNode = rule.onNodeWithTag("source-refresh-${sourceId.raw}")
            val browserNode = rule.onNodeWithTag("source-browser-${sourceId.raw}")
            refreshNode.assertIsDisplayed()
            browserNode.assertIsDisplayed()
            val refreshBounds = refreshNode.getUnclippedBoundsInRoot()
            val browserBounds = browserNode.getUnclippedBoundsInRoot()
            assertTrue(
                refreshBounds.right <= browserBounds.left,
                "刷新图标应在浏览器图标左侧：refresh=$refreshBounds, browser=$browserBounds",
            )

            refreshNode.performMouseInput { click() }
            rule.runOnIdle {
                assertEquals(1, refreshCount)
                assertEquals(sourceId, refreshedId)
            }

            state = SourceSearchState.Loading
            rule.waitForIdle()
            refreshNode.performMouseInput { click() }
            rule.runOnIdle {
                assertEquals(1, refreshCount, "加载中点击单源刷新不应重复触发")
            }
        } finally {
            SourceRegistry.unregisterDynamic(sourceId)
        }
    }
}
