package app.gamanga.desktop.core.webview

import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OsrAndHandoffTest {

    private class FakeHost : AutoCloseable {
        val closeCount = AtomicInteger(0)
        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private fun solidBgraBuffer(width: Int, height: Int, fillByte: Byte): ByteBuffer {
        val bytes = ByteArray(width * height * 4) { fillByte }
        return ByteBuffer.wrap(bytes)
    }

    @Test
    fun osrPaintDispatcher_hiddenProbeSkipsBitmapAllocationWhileTrackingViewport() {
        val convertCalls = AtomicInteger(0)
        val published = AtomicInteger(0)
        val latestMetrics = AtomicReference(OsrFrameMetrics())

        val dispatcher = OsrPaintDispatcher(
            mode = OsrRenderMode.HIDDEN_PROBE,
            converter = { _, _, _ ->
                convertCalls.incrementAndGet()
                ImageBitmap(1, 1)
            },
            onFramePublished = { published.incrementAndGet() },
            onMetricsUpdated = { latestMetrics.set(it) },
        )

        // Blank and popup paints must be ignored
        dispatcher.onPaint(popup = true, buffer = solidBgraBuffer(4, 4, 1), width = 4, height = 4)
        dispatcher.onPaint(popup = false, buffer = null, width = 0, height = 0)
        assertEquals(0L, latestMetrics.get().frameCount)

        // Normal and resized paints update viewport metrics without touching pixel conversion
        dispatcher.onPaint(popup = false, buffer = solidBgraBuffer(800, 600, 1), width = 800, height = 600)
        dispatcher.onPaint(popup = false, buffer = solidBgraBuffer(1280, 720, 2), width = 1280, height = 720)

        assertEquals(0, convertCalls.get(), "Hidden probe must not allocate or convert ImageBitmap")
        assertEquals(0, published.get(), "Hidden probe must not publish visible ImageBitmap frames")
        assertEquals(1280, latestMetrics.get().width)
        assertEquals(720, latestMetrics.get().height)
        assertEquals(2L, latestMetrics.get().frameCount)
    }

    @Test
    fun osrPaintDispatcher_visibleModeCoalescesBurstFramesAndStopsAfterClose() {
        val convertCalls = AtomicInteger(0)
        val lastConvertedSize = AtomicReference(0 to 0)
        val lastFirstByte = AtomicInteger(-1)
        val publishedCount = AtomicInteger(0)
        val queuedTasks = mutableListOf<() -> Unit>()

        val dispatcher = OsrPaintDispatcher(
            mode = OsrRenderMode.VISIBLE,
            converter = { bytes, w, h ->
                convertCalls.incrementAndGet()
                lastConvertedSize.set(w to h)
                lastFirstByte.set(bytes[0].toInt() and 0xFF)
                ImageBitmap(w, h)
            },
            onFramePublished = { publishedCount.incrementAndGet() },
            scheduleConvert = { task -> queuedTasks.add(task) },
        )

        // Push 4 bursty frames before conversion worker drains
        dispatcher.onPaint(popup = false, buffer = solidBgraBuffer(2, 2, 10), width = 2, height = 2)
        dispatcher.onPaint(popup = false, buffer = solidBgraBuffer(2, 2, 20), width = 2, height = 2)
        dispatcher.onPaint(popup = false, buffer = solidBgraBuffer(4, 4, 30), width = 4, height = 4)
        dispatcher.onPaint(popup = false, buffer = solidBgraBuffer(4, 4, 40), width = 4, height = 4)

        assertEquals(1, queuedTasks.size, "Burst paints should coalesce into a single scheduled conversion")
        queuedTasks.removeFirst().invoke()

        assertEquals(1, convertCalls.get(), "Coalesced burst must convert only the latest frame")
        assertEquals(4 to 4, lastConvertedSize.get())
        assertEquals(40, lastFirstByte.get())
        assertEquals(1, publishedCount.get())

        // After close, further paints must not convert or publish
        dispatcher.close()
        dispatcher.onPaint(popup = false, buffer = solidBgraBuffer(4, 4, 50), width = 4, height = 4)
        assertEquals(1, convertCalls.get())
        assertEquals(1, publishedCount.get())
    }

    @Test
    fun osrPaintDispatcher_resizesBackingBufferToExactFrameSize() {
        val observedSizes = mutableListOf<Int>()
        val dispatcher = OsrPaintDispatcher(
            mode = OsrRenderMode.VISIBLE,
            converter = { bytes, w, h ->
                observedSizes.add(bytes.size)
                OsrFrameConverter.convertBytesToImageBitmap(bytes, w, h)
            },
            scheduleConvert = { task -> task() },
        )

        dispatcher.onPaint(popup = false, buffer = solidBgraBuffer(8, 6, 12), width = 8, height = 6)
        dispatcher.onPaint(popup = false, buffer = solidBgraBuffer(4, 3, 34), width = 4, height = 3)
        assertEquals(listOf(8 * 6 * 4, 4 * 3 * 4), observedSizes)
    }

    @Test
    fun hostCreationHandoff_closesExactlyOnceOnCancelOrFailureAcrossStages() = runBlocking {
        // 1. Cancel while slow IO creation is running -> created host must be closed exactly once
        val started = CountDownLatch(1)
        val releaseCreate = CountDownLatch(1)
        val createdDuringCancel = AtomicReference<FakeHost?>(null)
        val handedOffDuringCancel = AtomicReference<FakeHost?>(null)

        val job = launch(Dispatchers.Default) {
            createAndHandOffHost(
                createDispatcher = Dispatchers.IO,
                create = {
                    started.countDown()
                    releaseCreate.await(3, TimeUnit.SECONDS)
                    FakeHost().also { createdDuringCancel.set(it) }
                },
                handOff = { handedOffDuringCancel.set(it) },
            )
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        job.cancel()
        releaseCreate.countDown()
        job.join()

        val cancelledHost = createdDuringCancel.get()
        assertTrue(cancelledHost != null)
        assertNull(handedOffDuringCancel.get(), "Cancelled creation must never publish host")
        assertEquals(1, cancelledHost.closeCount.get(), "Cancelled host must be closed exactly once")

        // 2. Cancel in the dispatch window AFTER IO create succeeds but BEFORE caller thread handoff runs
        val gateExecutor = Executors.newSingleThreadExecutor()
        val callerDispatcher: CoroutineDispatcher = gateExecutor.asCoroutineDispatcher()
        try {
            val blockCallerThread = CountDownLatch(1)
            val callerBlocked = CountDownLatch(1)
            val ioFinished = CountDownLatch(1)
            val windowHost = AtomicReference<FakeHost?>(null)
            val windowPublished = AtomicReference<FakeHost?>(null)

            val windowJob = launch(callerDispatcher) {
                createAndHandOffHost(
                    createDispatcher = Dispatchers.IO,
                    create = {
                        // Block caller thread so resuming from IO queues on callerDispatcher
                        gateExecutor.execute {
                            callerBlocked.countDown()
                            blockCallerThread.await(3, TimeUnit.SECONDS)
                        }
                        callerBlocked.await(2, TimeUnit.SECONDS)
                        FakeHost().also {
                            windowHost.set(it)
                            ioFinished.countDown()
                        }
                    },
                    handOff = { windowPublished.set(it) },
                )
            }
            assertTrue(ioFinished.await(2, TimeUnit.SECONDS))
            delay(50)
            windowJob.cancel()
            blockCallerThread.countDown()
            windowJob.join()

            assertNull(windowPublished.get(), "Host cancelled during dispatcher switch must not be handed off")
            assertEquals(1, windowHost.get()?.closeCount?.get(), "Host cancelled during switch must be closed exactly once")
        } finally {
            gateExecutor.shutdownNow()
        }

        // 3. Exception thrown inside handOff closes host exactly once
        val failedHandoffHost = AtomicReference<FakeHost?>(null)
        assertFailsWith<IllegalStateException> {
            createAndHandOffHost(
                createDispatcher = Dispatchers.IO,
                create = { FakeHost().also { failedHandoffHost.set(it) } },
                handOff = { throw IllegalStateException("publish failed") },
            )
        }
        assertEquals(1, failedHandoffHost.get()?.closeCount?.get(), "Failed handoff must close host exactly once")

        // 4. Normal handoff does not close host during creation
        val okHost = AtomicReference<FakeHost?>(null)
        val returned = createAndHandOffHost(
            createDispatcher = Dispatchers.IO,
            create = { FakeHost() },
            handOff = { okHost.set(it) },
        )
        assertEquals(returned, okHost.get())
        assertEquals(0, returned.closeCount.get())
    }

    @Test
    fun sanitizeCefTitle_truncatesOversizedTitles() {
        assertEquals("", sanitizeCefTitle(null))
        assertEquals("normal title", sanitizeCefTitle("normal title"))
        val oversized = "x".repeat(20_000)
        assertEquals(8_192, sanitizeCefTitle(oversized).length)
    }
}
