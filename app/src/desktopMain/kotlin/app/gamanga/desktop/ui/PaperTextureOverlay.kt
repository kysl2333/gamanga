package app.gamanga.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import kotlin.math.cos
import kotlin.math.sin

/**
 * 护眼模式真实纸质纹理叠层。
 *
 * 在 `ReaderFilterPreset.WARM` 淡淡暖色调之上，叠加一块可无缝平铺的程序化纸纤维纹理
 * （`BlendMode.Multiply`），使白底呈现出轻微的真实纸张颗粒感，同时保持黑线墨色清晰、
 * 不拦截任何鼠标/滚轮交互。
 */
@Composable
internal fun PaperTextureOverlay(modifier: Modifier = Modifier) {
    val brush = remember {
        ShaderBrush(
            ImageShader(
                image = PaperTextureCache.tile,
                tileModeX = TileMode.Repeated,
                tileModeY = TileMode.Repeated,
            )
        )
    }
    Canvas(modifier = modifier) {
        drawRect(
            brush = brush,
            alpha = 0.42f,
            blendMode = BlendMode.Multiply,
        )
    }
}

private object PaperTextureCache {
    private const val TILE_SIZE = 128

    val tile: ImageBitmap by lazy { buildTile() }

    private fun buildTile(): ImageBitmap {
        val pixels = ByteArray(TILE_SIZE * TILE_SIZE * 4)
        val tau = (Math.PI * 2.0) / TILE_SIZE

        // 预先生成 28 条轻微的纸浆纤维笔触（无缝环绕）
        val fiber = FloatArray(TILE_SIZE * TILE_SIZE)
        var seed = 0x5A17C931L
        fun nextRand(): Float {
            seed = (seed * 6364136223846793005L + 1442695040888963407L)
            return ((seed ushr 33).toInt() and 0x7FFFFFFF) / 2147483647f
        }
        repeat(42) {
            val sx = nextRand() * TILE_SIZE
            val sy = nextRand() * TILE_SIZE
            val angle = nextRand() * Math.PI * 2.0
            val len = 6 + (nextRand() * 14f).toInt()
            val strength = 0.35f + nextRand() * 0.45f
            val dx = cos(angle).toFloat()
            val dy = sin(angle).toFloat()
            for (step in 0 until len) {
                val px = ((sx + dx * step).toInt() % TILE_SIZE + TILE_SIZE) % TILE_SIZE
                val py = ((sy + dy * step).toInt() % TILE_SIZE + TILE_SIZE) % TILE_SIZE
                val idx = py * TILE_SIZE + px
                fiber[idx] = (fiber[idx] + strength).coerceAtMost(1f)
            }
        }

        var off = 0
        for (y in 0 until TILE_SIZE) {
            val ay = y * tau
            for (x in 0 until TILE_SIZE) {
                val ax = x * tau
                // 极轻的周期性纸面起伏（无缝拼接）
                val wave = (
                    sin(ax * 2.0 + ay) * 0.45 +
                        cos(ax * 3.0 - ay * 2.0) * 0.35 +
                        sin(ax * 5.0 + ay * 4.0) * 0.20
                    ).toFloat()
                // 高频细颗粒（确定性哈希）
                var h = (x * 374761393) xor (y * 668265263) xor 0x27D4EB2D
                h = (h xor (h ushr 13)) * 1274126177
                val fine = (((h ushr 16) and 0xFF) / 255f - 0.5f) * 2f

                val f = fiber[y * TILE_SIZE + x]
                // 纸张基色：极浅暖白 + 细微颗粒 + 轻微纤维暗纹
                val delta = (fine * 7.5f + wave * 3.0f - f * 10.5f)
                val r = (252f + delta).toInt().coerceIn(220, 255)
                val g = (249f + delta * 1.03f).toInt().coerceIn(216, 255)
                val b = (241f + delta * 1.08f).toInt().coerceIn(206, 252)

                // RGBA_8888 字节序
                pixels[off++] = r.toByte()
                pixels[off++] = g.toByte()
                pixels[off++] = b.toByte()
                pixels[off++] = 0xFF.toByte()
            }
        }
        val info = ImageInfo(TILE_SIZE, TILE_SIZE, ColorType.RGBA_8888, ColorAlphaType.OPAQUE)
        return Image.makeRaster(info, pixels, TILE_SIZE * 4).use { it.toComposeImageBitmap() }
    }
}
