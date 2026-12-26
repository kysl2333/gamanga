package app.gamanga.desktop.ui

import app.gamanga.desktop.source.BangumiClient
import app.gamanga.desktop.ui.recommend.RecommendState
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.random.Random
import kotlin.test.*
import kotlinx.coroutines.test.runTest

class RecommendRandomTest {
    private fun item(id: Int) = BangumiClient.Item(id, "漫画$id", null, null, null)

    @Test fun `detail tag opens filtered discovery and exits random mode`() = runTest {
        val prefs = Preferences.userRoot().node("Gamanga/tests/tag-${UUID.randomUUID()}")
        var requested = ""
        val state = RecommendState(backgroundScope, prefs, { keyword, category, _, _, _ ->
            assertEquals("", keyword)
            requested = category
            BangumiClient.Page(listOf(item(7)), 1)
        })
        try {
            state.setRandomMode(true)
            state.keyword = "旧搜索"
            state.tab = "最近浏览"
            state.stack.add(RecommendState.Detail(item(1)))
            state.browseTag("异世界")
            testScheduler.runCurrent()
            assertEquals("发现", state.tab)
            assertEquals("异世界", state.category)
            assertEquals("异世界", requested)
            assertFalse(state.random)
            assertTrue(state.stack.isEmpty())
            assertEquals(listOf(7), state.items.map { it.id })
        } finally { prefs.removeNode() }
    }

    @Test fun `random batches are finite unique and refresh keeps current ids and order`() = runTest {
        val prefs = Preferences.userRoot().node("Gamanga/tests/random-${UUID.randomUUID()}")
        val calls = mutableListOf<Pair<Int, Boolean>>()
        val state = RecommendState(backgroundScope, prefs, { _, _, _, offset, refresh ->
            calls += offset to refresh
            BangumiClient.Page((offset until offset + 30).map(::item), 120)
        }, Random(42))
        try {
            state.setRandomMode(true)
            testScheduler.runCurrent()
            val first = state.items.map { it.id }
            assertEquals(30, first.size)
            val beforeMore = calls.size
            state.search(true)
            testScheduler.runCurrent()
            assertEquals(beforeMore, calls.size, "随机页不自动追加")
            state.refresh()
            testScheduler.runCurrent()
            assertEquals(first, state.items.map { it.id })
            assertTrue(calls.last().second, "刷新必须绕过响应缓存")
            state.nextRandomBatch()
            testScheduler.runCurrent()
            assertEquals(30, state.items.size)
            assertTrue(state.items.none { it.id in first }, "下一批不重复上一批")
        } finally { prefs.removeNode() }
    }

    @Test fun `exhausted pool stays bounded and failure keeps previous batch`() = runTest {
        val prefs = Preferences.userRoot().node("Gamanga/tests/random-${UUID.randomUUID()}")
        var calls = 0
        var fail = false
        val state = RecommendState(backgroundScope, prefs, { _, _, _, _, _ ->
            calls++
            if (fail) throw IllegalStateException("fixture failure")
            BangumiClient.Page((1..12).map(::item), 12)
        }, Random(1))
        try {
            state.setRandomMode(true)
            testScheduler.runCurrent()
            val original = state.items
            assertEquals(12, original.size)
            val before = calls
            state.nextRandomBatch()
            testScheduler.runCurrent()
            assertEquals(original, state.items)
            assertTrue(calls - before <= 4)
            assertNotNull(state.message)
            fail = true
            state.nextRandomBatch()
            testScheduler.runCurrent()
            assertEquals(original, state.items)
            assertFalse(state.loading)
        } finally { prefs.removeNode() }
    }

    @Test fun `cancelled old batch never overwrites newer query`() = runTest {
        val prefs = Preferences.userRoot().node("Gamanga/tests/random-${UUID.randomUUID()}")
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val state = RecommendState(backgroundScope, prefs, { keyword, _, _, _, _ ->
            if (keyword.isEmpty()) {
                started.complete(Unit)
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
                BangumiClient.Page(listOf(item(1)), 1)
            } else BangumiClient.Page(listOf(item(99)), 1)
        }, Random(1))
        try {
            state.setRandomMode(true)
            testScheduler.runCurrent()
            assertTrue(started.isCompleted)
            state.keyword = "新查询"
            state.search()
            testScheduler.runCurrent()
            assertEquals(listOf(99), state.items.map { it.id })
            release.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(listOf(99), state.items.map { it.id })
        } finally { release.complete(Unit); prefs.removeNode() }
    }

    @Test fun `large empty high pages in random batch fall back to populated low pages on first tap`() = runTest {
        val prefs = Preferences.userRoot().node("Gamanga/tests/random-empty-${UUID.randomUUID()}")
        val state = RecommendState(backgroundScope, prefs, { _, _, _, offset, _ ->
            if (offset == 0 || offset == 30) BangumiClient.Page((1..30).map { item(it + offset) }, 6000)
            else BangumiClient.Page(emptyList(), 6000)
        }, Random(7))
        try {
            state.setRandomMode(true)
            testScheduler.runCurrent()
            assertTrue(state.items.isNotEmpty(), "高位偏移为空时应自动回退低位并返回漫画")
            assertNull(state.message, "成功取到漫画后不应弹出无新漫画提示")
        } finally { prefs.removeNode() }
    }

    @Test fun `category pagination keeps items beyond 120 without dropping head and duplicate tap is ignored`() = runTest {
        val prefs = Preferences.userRoot().node("Gamanga/tests/cat-scroll-${UUID.randomUUID()}")
        var calls = 0
        val state = RecommendState(backgroundScope, prefs, { _, _, _, offset, _ ->
            calls++
            BangumiClient.Page((offset + 1..offset + 30).map(::item), 300)
        })
        try {
            state.selectCategory("恋爱")
            testScheduler.runCurrent()
            repeat(5) {
                state.search(more = true)
                testScheduler.runCurrent()
            }
            assertEquals(180, state.items.size, "分页超过 120 项不应裁掉头部造成回弹")
            assertEquals(1, state.items.first().id)

            val callsBefore = calls
            state.selectCategory("恋爱")
            testScheduler.runCurrent()
            assertEquals(callsBefore, calls, "重复点击当前已选中标签不应重置刷新")
        } finally { prefs.removeNode() }
    }

    @Test fun `pagination and retry use committed query while draft changes and submit resets offset`() = runTest {
        val prefs = Preferences.userRoot().node("Gamanga/tests/draft-commit-${UUID.randomUUID()}")
        val requests = mutableListOf<Triple<String, String, Int>>()
        var failNext = false
        val state = RecommendState(backgroundScope, prefs, { keyword, category, _, offset, _ ->
            requests += Triple(keyword, category, offset)
            if (failNext) {
                failNext = false
                throw IllegalStateException("transient error")
            }
            BangumiClient.Page((offset + 1..offset + 30).map(::item), 120)
        })
        try {
            state.keyword = "海贼"
            state.search()
            testScheduler.runCurrent()
            assertEquals("海贼", state.submittedKeyword)
            assertEquals(Triple("海贼", "全部", 0), requests.last())
            assertEquals(30, state.items.size)

            // 修改草稿词但不提交，续页必须仍使用已提交的旧查询词
            state.keyword = "火影"
            state.search(more = true)
            testScheduler.runCurrent()
            assertEquals("海贼", state.submittedKeyword)
            assertEquals(Triple("海贼", "全部", 30), requests.last())
            assertEquals(60, state.items.size)

            // 续页失败后再次改草稿词并重试，仍应使用旧已提交查询词与原 offset
            failNext = true
            state.search(more = true)
            testScheduler.runCurrent()
            assertNotNull(state.error)
            state.keyword = "进击的巨人"
            state.retry()
            testScheduler.runCurrent()
            assertEquals("海贼", state.submittedKeyword)
            assertEquals(Triple("海贼", "全部", 60), requests.last())
            assertEquals(90, state.items.size)

            // 显式提交搜索后，更新已提交查询并将 offset 归零
            state.search()
            testScheduler.runCurrent()
            assertEquals("进击的巨人", state.submittedKeyword)
            assertEquals(Triple("进击的巨人", "全部", 0), requests.last())
            assertEquals(30, state.items.size)
        } finally { prefs.removeNode() }
    }

    @Test fun `stratified random pool spreads offsets across buckets and persists recent ids`() = runTest {
        val prefs = Preferences.userRoot().node("Gamanga/tests/random-persist-${UUID.randomUUID()}")
        try {
            val state1 = RecommendState(
                scope = backgroundScope,
                prefs = prefs,
                searchPage = { _, _, _, offset, _ ->
                    BangumiClient.Page((offset + 1..offset + 30).map(::item), 3000)
                },
                randomizer = Random(123),
            )
            val offsets = state1.pickStratifiedOffsets(pageCount = 100, targetCount = 4)
            assertEquals(4, offsets.size)
            assertEquals(4, offsets.distinct().size)
            assertTrue(offsets.any { it >= 1500 }, "分层随机抽样应覆盖中后段页面而非局限于首页")

            state1.setRandomMode(true)
            testScheduler.runCurrent()
            val firstBatch = state1.items.map { it.id }.toSet()
            assertEquals(30, firstBatch.size)
            val persisted = prefs.get("recentRandomIds", "")
            assertTrue(persisted.isNotBlank(), "随机出批后应持久化 recentRandomIds")

            val state2 = RecommendState(
                scope = backgroundScope,
                prefs = prefs,
                searchPage = { _, _, _, offset, _ ->
                    BangumiClient.Page((offset + 1..offset + 30).map(::item), 3000)
                },
                randomizer = Random(123),
            )
            state2.initialize()
            state2.nextRandomBatch()
            testScheduler.runCurrent()
            val secondBatch = state2.items.map { it.id }.toSet()
            assertTrue(secondBatch.none { it in firstBatch }, "重启恢复后不应立即重复上一批 ID")
        } finally { prefs.removeNode() }
    }
}
