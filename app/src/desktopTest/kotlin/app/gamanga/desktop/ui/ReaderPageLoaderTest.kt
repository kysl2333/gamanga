package app.gamanga.desktop.ui

import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.ui.reader.loadChapterPages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 取图 effect 的「取消 vs 失败」分流（复发修复的回归锁）。
 *
 * 用户实测症状：G社「无缓存切换有缓存的章节时也可能触发（取图失败），点重试就会恢复」。
 * 根因是旧实现用 `runCatching` 把换话时抛来的 CancellationException 也吞了，
 * 被取消的旧协程以僵尸身份把 error 写回已经出图的新章节。这里把三条契约锁住：
 * 成功只走 onSuccess、真失败才走 onError、取消原样抛出且不碰任何回调。
 */
class ReaderPageLoaderTest {

    @Test
    fun `success only calls onSuccess`() = runTest {
        var ok: List<PageImage>? = null
        var err: String? = null
        loadChapterPages(
            load = { listOf(PageImage("a"), PageImage("b")) },
            onSuccess = { ok = it },
            onError = { err = it },
        )
        assertEquals(listOf("a", "b"), ok?.map { it.url })
        assertNull(err)
    }

    @Test
    fun `failure routes message to onError`() = runTest {
        var err: String? = null
        loadChapterPages(
            load = { throw IllegalStateException("boom") },
            onSuccess = { error("onSuccess 不应被调用") },
            onError = { err = it },
        )
        assertEquals("boom", err)
    }

    @Test
    fun `failure without message falls back to class name`() = runTest {
        var err: String? = null
        loadChapterPages(
            load = { throw IllegalStateException() },
            onSuccess = { error("onSuccess 不应被调用") },
            onError = { err = it },
        )
        assertEquals("IllegalStateException", err)
    }

    @Test
    fun `cancellation is rethrown and writes no state`() = runTest {
        assertFailsWith<CancellationException> {
            loadChapterPages(
                load = { throw CancellationException("换话了") },
                onSuccess = { error("onSuccess 不应被调用") },
                onError = { error("onError 不应被调用") },
            )
        }
    }

    /**
     * 复现用户报的场景：旧取图协程在 load 里挂着（G社探针一轮 3~5 秒），
     * 用户切到有缓存的章节 → 旧协程被取消。旧代码在这里把
     * 「Job was cancelled」写进 error，盖住新章节已出图的页面。
     */
    @Test
    fun `cancelled in-flight load leaves newer chapter state untouched`() = runTest {
        var ok: List<PageImage>? = null
        var err: String? = null
        var ranToCompletion = false
        val job = launch {
            loadChapterPages(
                load = { delay(10_000); listOf(PageImage("slow")) },
                onSuccess = { ok = it },
                onError = { err = it },
            )
            ranToCompletion = true // 吞掉取消的僵尸协程会执行到这一行
        }
        runCurrent() // 让 load 挂到 delay 上（协程真正在取图中）
        job.cancelAndJoin()

        assertNull(ok, "被取消的取图不得当作成功")
        assertNull(err, "被取消的取图不得写成错误（僵尸协程不得盖掉新章节）")
        assertFalse(ranToCompletion, "取消必须重新抛出，而不是被吞掉后正常返回")
        assertTrue(job.isCancelled)
    }

    @Test
    fun `ReaderChapterLoadState guards progress until ready and preserves pending restore across retries`() {
        var state = app.gamanga.desktop.ui.reader.ReaderChapterLoadState()
        assertFalse(state.canPersistProgress("ch1", 0))

        // 打开章节带初始恢复页 12，加载中严禁落库进度
        state = state.beginLoad("ch1", explicitRestorePage = 12)
        val gen1 = state.generation
        assertFalse(state.canPersistProgress("ch1", 0))
        assertFalse(state.canPersistProgress("ch1", 20))
        assertEquals(12, state.resolveRestorePage(20))

        // 首次加载失败后原地重试，pendingRestorePage 必须保留
        state = state.beginLoad("ch1", explicitRestorePage = null)
        val gen2 = state.generation
        assertEquals(12, state.pendingRestorePage)
        assertFalse(state.canPersistProgress("ch1", 20))

        // 过期代际回调被忽略
        val afterStale = state.markReady("ch1", gen1, 20)
        assertFalse(afterStale.isReady)

        // 当前代际就绪后允许写库并消费 pendingRestorePage
        state = state.markReady("ch1", gen2, 20)
        assertTrue(state.isReady)
        assertNull(state.pendingRestorePage)
        assertTrue(state.canPersistProgress("ch1", 20))
        assertFalse(state.canPersistProgress("ch2", 20))

        // 切到另一章后重置待恢复页为 0，且需重新等待就绪
        state = state.beginLoad("ch2", explicitRestorePage = null)
        assertEquals(0, state.pendingRestorePage)
        assertFalse(state.canPersistProgress("ch2", 20))
    }

    @Test
    fun `resolveChapterPagesWithLocalFirst runs slow local enumeration on IO without blocking caller`() = kotlinx.coroutines.runBlocking {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val remoteCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val callerThread = Thread.currentThread().name
        var localThread: String? = null

        val job = async(kotlinx.coroutines.Dispatchers.Default) {
            resolveChapterPagesWithLocalFirst(
                localKey = "manga#ch1",
                loadLocalPages = {
                    localThread = Thread.currentThread().name
                    started.countDown()
                    release.await(4, java.util.concurrent.TimeUnit.SECONDS)
                    listOf(PageImage("file:///p0.png"), PageImage("file:///p1.png"))
                },
                loadRemotePages = {
                    remoteCalls.incrementAndGet()
                    listOf(PageImage("https://example.com/remote.png"))
                },
            )
        }
        assertTrue(started.await(3, java.util.concurrent.TimeUnit.SECONDS), "离线枚举应在后台 IO 线程启动")
        assertTrue(localThread != null && localThread != callerThread, "离线查库与目录枚举不得阻塞调用线程")
        release.countDown()
        val pages = job.await()
        assertEquals(listOf("file:///p0.png", "file:///p1.png"), pages.map { it.url })
        assertEquals(0, remoteCalls.get(), "完整离线页命中时不得触发远端回源")
    }

    @Test
    fun `resolveChapterPagesWithLocalFirst falls back to remote when local pages are incomplete`() = runTest {
        var remoteCalled = false
        val pages = resolveChapterPagesWithLocalFirst(
            localKey = "manga#ch-incomplete",
            loadLocalPages = { emptyList() },
            loadRemotePages = {
                remoteCalled = true
                listOf(PageImage("https://example.com/1.png"))
            },
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        assertTrue(remoteCalled)
        assertEquals(listOf("https://example.com/1.png"), pages.map { it.url })
    }

    @Test
    fun `resolveChapterPagesWithLocalFirst propagates cancellation without remote fallback or stale publish`() = runTest {
        var remoteCalled = false
        var published: List<PageImage>? = null
        val job = launch {
            loadChapterPages(
                load = {
                    resolveChapterPagesWithLocalFirst(
                        localKey = "manga#ch-slow",
                        loadLocalPages = {
                            delay(10_000)
                            listOf(PageImage("file:///stale.png"))
                        },
                        loadRemotePages = {
                            remoteCalled = true
                            listOf(PageImage("https://example.com/stale-remote.png"))
                        },
                        ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
                    )
                },
                onSuccess = { published = it },
                onError = { error("取消不得触发 onError") },
            )
        }
        runCurrent()
        job.cancelAndJoin()
        assertFalse(remoteCalled, "离线枚举被取消时绝不能降级触发远端回源")
        assertNull(published, "被取消的过期离线结果不得发布")
    }

    @Test
    fun `appendStripChunkAndLaunchWarmup appends immediately despite slow first image and cancels warmup with scope`() = runTest {
        var appended = false
        val warmupStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        var warmupCancelled = false
        val warmScope = kotlinx.coroutines.CoroutineScope(coroutineContext + kotlinx.coroutines.SupervisorJob())

        val warmJob = appendStripChunkAndLaunchWarmup(
            warmScope = warmScope,
            nextPages = listOf(PageImage("https://example.com/1.png"), PageImage("https://example.com/2.png")),
            warmCount = 1,
            isGenerationActive = { true },
            onAppendChunk = { appended = true },
            warmPage = {
                warmupStarted.complete(Unit)
                try {
                    delay(10_000)
                } catch (e: CancellationException) {
                    warmupCancelled = true
                    throw e
                }
            },
        )
        assertTrue(appended, "下一话页表就绪后必须立即追加，不得等待慢首图预热完成")
        assertTrue(warmJob != null && warmJob.isActive)
        runCurrent()
        assertTrue(warmupStarted.isCompleted)
        warmScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        warmJob.join()
        assertTrue(warmupCancelled, "切章或关闭阅读窗取消作用域时，后台首图预热必须随之取消")
    }

    @Test
    fun `resolveAutoScrollEndAction waits for seamless append and respects end or blocked chapter`() {
        assertEquals(
            AutoScrollEndAction.WAIT_SEAMLESS_APPEND,
            resolveAutoScrollEndAction(
                streamActive = true,
                autoNextChapter = true,
                hasNextForCurrent = true,
                nextChapterIdForStreamTail = "ch-2",
                appendBlockedChapterId = null,
            ),
            "条漫无缝衔接触底且存在下一话时应停驻等待而非重开会话",
        )
        assertEquals(
            AutoScrollEndAction.SHOW_END_PANEL_AND_STOP,
            resolveAutoScrollEndAction(
                streamActive = true,
                autoNextChapter = true,
                hasNextForCurrent = false,
                nextChapterIdForStreamTail = null,
                appendBlockedChapterId = null,
            ),
            "末章或卷末无同分组下一话时应展示结束面板并停止，不跨话卷",
        )
        assertEquals(
            AutoScrollEndAction.STOP_ONLY,
            resolveAutoScrollEndAction(
                streamActive = true,
                autoNextChapter = true,
                hasNextForCurrent = true,
                nextChapterIdForStreamTail = "ch-2",
                appendBlockedChapterId = "ch-2",
            ),
            "下一话加载失败被阻断时应干净停止自动滚动",
        )
        assertEquals(
            AutoScrollEndAction.STOP_ONLY,
            resolveAutoScrollEndAction(
                streamActive = false,
                autoNextChapter = false,
                hasNextForCurrent = true,
                nextChapterIdForStreamTail = "ch-2",
                appendBlockedChapterId = null,
            ),
        )
        assertEquals(
            AutoScrollEndAction.JUMP_NEXT_CHAPTER,
            resolveAutoScrollEndAction(
                streamActive = false,
                autoNextChapter = true,
                hasNextForCurrent = true,
                nextChapterIdForStreamTail = "ch-2",
                appendBlockedChapterId = null,
            ),
        )
    }
}
