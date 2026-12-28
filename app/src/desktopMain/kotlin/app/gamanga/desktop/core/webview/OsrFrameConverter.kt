package app.gamanga.desktop.core.webview

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * OSR 帧消费模式：可见浏览器需要光栅化为 Compose [ImageBitmap]，
 * 隐藏探针仅需跟踪视口尺寸与帧就绪状态以维持原生合成与 rAF，跳过整帧像素拷贝。
 */
enum class OsrRenderMode {
    VISIBLE,
    HIDDEN_PROBE,
}

/** OSR 最新帧的轻量元数据（隐藏探针与视口收敛共用，不持有位图内存）。 */
data class OsrFrameMetrics(
    val width: Int = 0,
    val height: Int = 0,
    val frameCount: Long = 0L,
)

/**
 * CEF OSR 帧 → Compose [ImageBitmap] 零逐像素转换。
 *
 * CONSTRAINT: CEF OnPaint 在 Windows 上直接输出 BGRA 字节流（行主序自上而下、预乘 Alpha），
 * 与 Skia `ColorType.BGRA_8888` 内存布局完全一致，直接构建 Skia 光栅图可彻底省去
 * `BufferedImage(TYPE_INT_ARGB)` 逐像素循环与二次转换开销。
 */
object OsrFrameConverter {

    private val scratchLock = Any()
    private var scratchBuffer = ByteArray(0)

    fun convertToImageBitmap(buffer: ByteBuffer, width: Int, height: Int): ImageBitmap {
        require(width in 1..16384 && height in 1..16384) { "invalid frame size ${width}x$height" }
        val rowBytes = Math.multiplyExact(width, 4)
        val expectedBytes = Math.multiplyExact(rowBytes.toLong(), height.toLong())
        val view = buffer.duplicate()
        require(expectedBytes <= Int.MAX_VALUE.toLong() && view.remaining() >= expectedBytes.toInt()) {
            "insufficient OSR frame buffer: remaining=${view.remaining()} expected=$expectedBytes"
        }
        val needed = expectedBytes.toInt()
        val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        return synchronized(scratchLock) {
            if (scratchBuffer.size < needed) {
                scratchBuffer = ByteArray(needed)
            }
            view.get(scratchBuffer, 0, needed)
            Image.makeRaster(info, scratchBuffer, rowBytes).use { it.toComposeImageBitmap() }
        }
    }

    /** 直接从已校验长度的 BGRA 字节数组构建 Compose [ImageBitmap]（单次像素安装，免二次全帧重绘拷贝）。 */
    fun convertBytesToImageBitmap(bytes: ByteArray, width: Int, height: Int): ImageBitmap {
        require(width in 1..16384 && height in 1..16384) { "invalid frame size ${width}x$height" }
        val rowBytes = Math.multiplyExact(width, 4)
        val expectedBytes = Math.multiplyExact(rowBytes.toLong(), height.toLong())
        require(expectedBytes <= Int.MAX_VALUE.toLong() && bytes.size >= expectedBytes.toInt()) {
            "insufficient OSR byte array: size=${bytes.size} expected=$expectedBytes"
        }
        val needed = expectedBytes.toInt()
        val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        val bmp = org.jetbrains.skia.Bitmap()
        // CONSTRAINT: Skia installPixels 同步将数据拷入原生内存，长度精确匹配时直接复用调用方缓冲，避免 60fps 下每帧分配数 MB 临时数组。
        val pixels = if (bytes.size == needed) bytes else bytes.copyOf(needed)
        val installed = bmp.installPixels(info, pixels, rowBytes)
        check(installed) { "failed to install OSR BGRA pixels into Skia Bitmap" }
        bmp.setImmutable()
        return bmp.asComposeImageBitmap()
    }
}

/**
 * OSR paint 事件分发与合并器。
 *
 * CONSTRAINT: 原生 CEF `OnPaint` 传入的 `ByteBuffer` 仅在回调同步期内有效；
 * - [OsrRenderMode.HIDDEN_PROBE] 仅记录视口与帧计数，绝不拷贝像素或分配 Skia 位图；
 * - [OsrRenderMode.VISIBLE] 在回调内将像素拷贝至有界双缓冲并合并连续帧，避免突发刷帧时为被丢弃的中间帧分配 Skia 位图。
 */
internal class OsrPaintDispatcher(
    val mode: OsrRenderMode,
    private val converter: (ByteArray, Int, Int) -> ImageBitmap = OsrFrameConverter::convertBytesToImageBitmap,
    private val onFramePublished: (ImageBitmap) -> Unit = {},
    private val onMetricsUpdated: (OsrFrameMetrics) -> Unit = {},
    private val scheduleConvert: (() -> Unit) -> Unit = { task -> task() },
    minFrameIntervalMs: Long = 0L,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private val stageLock = ReentrantLock()
    private val stageCondition = stageLock.newCondition()
    private var writeBuf = ByteArray(0)
    private var readBuf = ByteArray(0)
    private var stagedWidth = 0
    private var stagedHeight = 0
    private var hasPending = false
    private var convertScheduled = false
    private var closed = false
    private var frameCount = 0L
    private var minIntervalNanos: Long = minFrameIntervalMs.coerceIn(0L, Long.MAX_VALUE / 1_000_000L) * 1_000_000L
    private var lastPublishNanos: Long = 0L
    private var hasPublished: Boolean = false

    /** 动态调整 OSR 帧发布最小间隔（毫秒），用于窗口失焦降频或恢复前景帧率。 */
    fun setMinFrameIntervalMs(intervalMs: Long) {
        val next = intervalMs.coerceIn(0L, Long.MAX_VALUE / 1_000_000L) * 1_000_000L
        stageLock.withLock {
            val shortened = next < minIntervalNanos
            minIntervalNanos = next
            if (shortened) {
                stageCondition.signalAll()
            }
        }
    }

    fun onPaint(popup: Boolean, buffer: ByteBuffer?, width: Int, height: Int) {
        if (popup || width !in 1..16384 || height !in 1..16384) return
        val metrics = stageLock.withLock {
            if (closed) return
            frameCount += 1L
            OsrFrameMetrics(width = width, height = height, frameCount = frameCount)
        }
        onMetricsUpdated(metrics)
        if (mode == OsrRenderMode.HIDDEN_PROBE) {
            return
        }
        val src = buffer ?: return
        val rowBytes = Math.multiplyExact(width, 4)
        val expectedBytes = Math.multiplyExact(rowBytes.toLong(), height.toLong())
        if (expectedBytes > Int.MAX_VALUE.toLong()) return
        val needed = expectedBytes.toInt()
        val view = src.duplicate()
        if (view.remaining() < needed) return

        var shouldSchedule = false
        stageLock.withLock {
            if (closed) return
            if (writeBuf.size != needed) {
                writeBuf = ByteArray(needed)
            }
            view.get(writeBuf, 0, needed)
            stagedWidth = width
            stagedHeight = height
            hasPending = true
            if (!convertScheduled) {
                convertScheduled = true
                shouldSchedule = true
            }
        }
        if (shouldSchedule) {
            scheduleConvert(::drainStagedFrames)
        }
    }

    private fun drainStagedFrames() {
        while (true) {
            var localBuf: ByteArray
            var w: Int
            var h: Int
            stageLock.withLock {
                while (true) {
                    if (closed || !hasPending) {
                        convertScheduled = false
                        return
                    }
                    val interval = minIntervalNanos
                    if (interval > 0L && hasPublished) {
                        val remainingNanos = interval - (nowNanos() - lastPublishNanos)
                        if (remainingNanos > 0L) {
                            try {
                                stageCondition.awaitNanos(remainingNanos.coerceAtMost(100_000_000L))
                                continue
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                convertScheduled = false
                                return
                            }
                        }
                    }
                    break
                }
                val tmp = readBuf
                readBuf = writeBuf
                writeBuf = tmp
                localBuf = readBuf
                w = stagedWidth
                h = stagedHeight
                hasPending = false
            }
            val bitmap = runCatching { converter(localBuf, w, h) }.getOrNull()
            if (bitmap != null && !isClosed()) {
                stageLock.withLock {
                    lastPublishNanos = nowNanos()
                    hasPublished = true
                }
                onFramePublished(bitmap)
            }
        }
    }

    private fun isClosed(): Boolean = stageLock.withLock { closed }

    fun close() {
        stageLock.withLock {
            closed = true
            hasPending = false
            writeBuf = ByteArray(0)
            readBuf = ByteArray(0)
            stageCondition.signalAll()
        }
    }
}
