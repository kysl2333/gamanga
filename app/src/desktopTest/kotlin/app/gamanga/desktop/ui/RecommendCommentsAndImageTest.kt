package app.gamanga.desktop.ui

import app.gamanga.desktop.source.BangumiClient
import app.gamanga.desktop.ui.recommend.DetailFoldSlotLimit
import app.gamanga.desktop.ui.recommend.RecommendImageCache
import app.gamanga.desktop.ui.recommend.RecommendState
import app.gamanga.desktop.ui.recommend.foldDetailGridItems
import app.gamanga.desktop.ui.recommend.sortRecommendComments
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.prefs.Preferences
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecommendCommentsAndImageTest {
    private fun sampleItem(id: Int) = BangumiClient.Item(id, "测试漫画$id", null, 8.2, id)
    private fun sampleComment(id: Long, text: String) = BangumiClient.Comment(
        id = id,
        username = "user$id",
        nickname = "读者$id",
        avatar = null,
        rate = 8,
        type = 2,
        comment = text,
        updatedAt = 1700000000L + id,
    )

    @Test fun loadCommentsPaginatesAndDeduplicatesById() = runBlocking {
        val prefs = Preferences.userRoot().node("Gamanga/tests/comments-page-${UUID.randomUUID()}")
        val job = SupervisorJob()
        val offsets = mutableListOf<Int>()
        try {
            val state = RecommendState(
                scope = CoroutineScope(job + Dispatchers.Default),
                prefs = prefs,
                fetchComments = { _, _, offset, _ ->
                    offsets.add(offset)
                    if (offset == 0) {
                        BangumiClient.CommentPage(
                            items = listOf(sampleComment(1L, "首条短评"), sampleComment(2L, "第二条短评")),
                            total = 3,
                        )
                    } else {
                        BangumiClient.CommentPage(
                            items = listOf(sampleComment(2L, "重复条目"), sampleComment(3L, "第三条短评")),
                            total = 3,
                        )
                    }
                },
            )
            val entry = RecommendState.Detail(sampleItem(101))
            state.loadComments(entry, reset = true)
            withTimeout(5000) { while (entry.commentsLoading || entry.comments.isEmpty()) delay(15) }
            assertEquals(listOf(1L, 2L), entry.comments.map { it.id })
            assertEquals(3, entry.commentsTotal)
            assertEquals(20, entry.commentsOffset)
            assertNull(entry.commentsError)

            state.loadComments(entry, reset = false)
            withTimeout(5000) { while (entry.commentsLoadingMore || entry.comments.size < 3) delay(15) }
            assertEquals(listOf(1L, 2L, 3L), entry.comments.map { it.id })
            assertEquals(listOf(0, 20), offsets)
        } finally {
            job.cancelAndJoin()
            prefs.removeNode()
        }
    }

    @Test fun loadCommentsAuthFailureSetsRequiresAuthAndConnectAutoRetries() = runBlocking {
        val prefs = Preferences.userRoot().node("Gamanga/tests/comments-auth-${UUID.randomUUID()}")
        val job = SupervisorJob()
        val receivedTokens = mutableListOf<String>()
        try {
            val state = RecommendState(
                scope = CoroutineScope(job + Dispatchers.Default),
                prefs = prefs,
                fetchComments = { _, _, _, tk ->
                    receivedTokens.add(tk)
                    if (tk.isBlank()) {
                        throw BangumiClient.AuthException(401, "未登录")
                    }
                    BangumiClient.CommentPage(
                        items = listOf(sampleComment(10L, "登录后可见评论")),
                        total = 1,
                    )
                },
                fetchAccount = { BangumiClient.Account("reader", null) },
                fetchCollections = { _, _, _, _, _ -> emptyList<BangumiClient.Collection>() to 0 },
            )
            val entry = RecommendState.Detail(sampleItem(202))
            state.stack.add(entry)
            state.loadComments(entry, reset = true)
            withTimeout(5000) { while (entry.commentsLoading || !entry.commentsRequiresAuth) delay(15) }
            assertTrue(entry.commentsRequiresAuth)
            assertNotNull(entry.commentsError)
            assertTrue(entry.comments.isEmpty())

            state.connect("fixture-token", persistCredential = false, silent = true)
            withTimeout(5000) { while (entry.comments.isEmpty() || entry.commentsLoading) delay(15) }
            assertFalse(entry.commentsRequiresAuth)
            assertNull(entry.commentsError)
            assertEquals(listOf(10L), entry.comments.map { it.id })
            assertEquals(listOf("", "fixture-token"), receivedTokens)
        } finally {
            job.cancelAndJoin()
            prefs.removeNode()
        }
    }

    @Test fun loadCommentsUnsupportedSetsFriendlyErrorWithoutAuthPrompt() = runBlocking {
        val prefs = Preferences.userRoot().node("Gamanga/tests/comments-404-${UUID.randomUUID()}")
        val job = SupervisorJob()
        try {
            val state = RecommendState(
                scope = CoroutineScope(job + Dispatchers.Default),
                prefs = prefs,
                fetchComments = { _, _, _, _ ->
                    throw BangumiClient.CommentsUnsupportedException("当前线路暂不支持获取评论")
                },
            )
            val entry = RecommendState.Detail(sampleItem(303))
            state.loadComments(entry, reset = true)
            withTimeout(5000) { while (entry.commentsLoading || entry.commentsError == null) delay(15) }
            assertFalse(entry.commentsRequiresAuth)
            assertEquals("当前线路暂不支持获取评论", entry.commentsError)
        } finally {
            job.cancelAndJoin()
            prefs.removeNode()
        }
    }

    @Test fun skiaDecodeScalesLargeImagesAndPreservesSmallDimensions() {
        fun pngBytes(w: Int, h: Int): ByteArray {
            val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            return try {
                ByteArrayOutputStream().use { out ->
                    ImageIO.write(img, "png", out)
                    out.toByteArray()
                }
            } finally {
                img.flush()
            }
        }

        val landscape = RecommendImageCache.decode(pngBytes(1200, 600))
        assertEquals(384, landscape.width)
        assertEquals(192, landscape.height)

        val portrait = RecommendImageCache.decode(pngBytes(960, 1440))
        assertEquals(256, portrait.width)
        assertEquals(384, portrait.height)

        val small = RecommendImageCache.decode(pngBytes(200, 150))
        assertEquals(200, small.width)
        assertEquals(150, small.height)
    }

    @Test fun sortRecommendCommentsOrdersLatestAndHotCorrectly() {
        val c1 = sampleComment(1L, "短评").copy(updatedAt = 300L, reactionsCount = 1)
        val c2 = sampleComment(2L, "这是一条比较长且互动最多的深度长评").copy(updatedAt = 100L, reactionsCount = 9)
        val c3 = sampleComment(3L, "这是一条字数更多的次热评，用于验证无更多互动时的排序").copy(updatedAt = 200L, reactionsCount = 1)

        assertEquals(
            listOf(1L, 3L, 2L),
            sortRecommendComments(listOf(c2, c1, c3), RecommendState.CommentSort.LATEST).map { it.id },
        )
        assertEquals(
            listOf(2L, 3L, 1L),
            sortRecommendComments(listOf(c1, c2, c3), RecommendState.CommentSort.HOT).map { it.id },
        )
    }

    @Test fun setCommentSortHotPrefetchesAdditionalPageWhenMoreExist() = runBlocking {
        val prefs = Preferences.userRoot().node("Gamanga/tests/comments-hot-${UUID.randomUUID()}")
        val job = SupervisorJob()
        val offsets = mutableListOf<Int>()
        try {
            val state = RecommendState(
                scope = CoroutineScope(job + Dispatchers.Default),
                prefs = prefs,
                fetchComments = { _, _, offset, _ ->
                    offsets.add(offset)
                    when (offset) {
                        0 -> BangumiClient.CommentPage(
                            items = listOf(sampleComment(1L, "最新短评").copy(updatedAt = 500L, reactionsCount = 0)),
                            total = 25,
                        )
                        20 -> BangumiClient.CommentPage(
                            items = listOf(sampleComment(2L, "高赞热评").copy(updatedAt = 100L, reactionsCount = 12)),
                            total = 25,
                        )
                        else -> BangumiClient.CommentPage(emptyList(), 25)
                    }
                },
            )
            val entry = RecommendState.Detail(sampleItem(404))
            state.loadComments(entry, reset = true)
            withTimeout(5000) { while (entry.commentsLoading || entry.comments.isEmpty()) delay(15) }
            assertEquals(RecommendState.CommentSort.LATEST, entry.commentSort)

            state.setCommentSort(entry, RecommendState.CommentSort.HOT)
            withTimeout(5000) { while (entry.commentsLoadingMore || entry.comments.size < 2) delay(15) }
            assertEquals(RecommendState.CommentSort.HOT, entry.commentSort)
            assertEquals(listOf(0, 20), offsets.take(2))
            assertEquals(2L, sortRecommendComments(entry.comments, entry.commentSort).first().id)
        } finally {
            job.cancelAndJoin()
            prefs.removeNode()
        }
    }

    @Test fun foldDetailGridItemsRespectsTwelveSlotCapAndExpand() {
        val exactTwelve = (1..DetailFoldSlotLimit).toList()
        val notFolded = foldDetailGridItems(exactTwelve, expanded = false)
        assertFalse(notFolded.isFolded)
        assertEquals(0, notFolded.hiddenCount)
        assertEquals(exactTwelve, notFolded.visible)

        val twentyItems = (1..20).toList()
        val folded = foldDetailGridItems(twentyItems, expanded = false)
        assertTrue(folded.isFolded)
        assertEquals(11, folded.visible.size)
        assertEquals(9, folded.hiddenCount)
        assertEquals((1..11).toList(), folded.visible)

        val expanded = foldDetailGridItems(twentyItems, expanded = true)
        assertFalse(expanded.isFolded)
        assertEquals(0, expanded.hiddenCount)
        assertEquals(twentyItems, expanded.visible)
    }
}
