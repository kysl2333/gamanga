package app.gamanga.desktop.core.webview

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.nio.ByteBuffer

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
}
