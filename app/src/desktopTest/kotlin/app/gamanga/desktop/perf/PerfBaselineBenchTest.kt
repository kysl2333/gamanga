package app.gamanga.desktop.perf

import app.gamanga.desktop.data.DiskCacheEntry
import app.gamanga.desktop.data.PageDiskCache
import app.gamanga.desktop.data.selectEvictions
import app.gamanga.desktop.model.DECODE_MAX_SIDE
import app.gamanga.desktop.model.TILE_HEIGHT_PX
import app.gamanga.desktop.model.planVerticalTiles
import app.gamanga.desktop.source.LocalArchiveImageReader
import app.gamanga.desktop.source.MediaAccess
import app.gamanga.desktop.ui.ImageCache
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Color
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.junit.Assume
import java.nio.file.Files
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 本地可控链路性能基线基准（默认跳过，传 `-Dgamanga.perf=1` 时运行）。
 *
 * 覆盖本地 CBZ 流式读取、超长条漫纵向分片解码与 L2 磁盘 LRU 缓存，不访问外部网络站点。
 */
class PerfBaselineBenchTest {

    private fun requirePerfMode() {
        Assume.assumeTrue("性能基线测试需传 -Dgamanga.perf=1", System.getProperty("gamanga.perf") == "1")
    }

    private fun encodeSamplePng(width: Int, height: Int, seed: Int): ByteArray =
        Surface.makeRasterN32Premul(width, height).use { surface ->
            val canvas = surface.canvas
            canvas.clear(Color.makeRGB(245, 245, 245))
            Paint().use { paint ->
                paint.color = Color.makeRGB((seed * 53) and 0xFF, (seed * 97) and 0xFF, (seed * 149) and 0xFF)
                canvas.drawRect(Rect.makeXYWH(16f, 16f, (width - 32).toFloat(), (height - 32).toFloat()), paint)
            }
            surface.makeImageSnapshot().use { img ->
                val data = img.encodeToData(EncodedImageFormat.PNG)
                    ?: error("PNG 编码失败：${width}x$height")
                data.use { it.bytes }
            }
        }

    private fun printMetric(name: String, samplesMs: List<Double>) {
        val sorted = samplesMs.sorted()
        fun pct(p: Double): Double {
            if (sorted.isEmpty()) return 0.0
            val idx = (ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
            return sorted[idx]
        }
        val line = String.format(
            Locale.US,
            "PERF_METRIC name=%s samples=%d min_ms=%.3f p50_ms=%.3f p95_ms=%.3f max_ms=%.3f",
            name,
            sorted.size,
            sorted.firstOrNull() ?: 0.0,
            pct(0.50),
            pct(0.95),
            sorted.lastOrNull() ?: 0.0,
        )
        println(line)
    }

    @Test
    fun `benchmark local cbz streaming and vertical tile decoding`() {
        requirePerfMode()
        val tempDir = Files.createTempDirectory("gamanga-perf-cbz-")
        try {
            val cbzPath = tempDir.resolve("sample-20p.cbz")
            val pageBytes = encodeSamplePng(900, 1280, seed = 1)
            ZipOutputStream(Files.newOutputStream(cbzPath)).use { zos ->
                for (i in 1..20) {
                    zos.putNextEntry(ZipEntry(String.format(Locale.US, "%03d.png", i)))
                    zos.write(pageBytes)
                    zos.closeEntry()
                }
            }

            val cbzReadSamples = mutableListOf<Double>()
            for (i in 1..20) {
                val uri = LocalArchiveImageReader.buildUri(cbzPath, String.format(Locale.US, "%03d.png", i))
                val t0 = System.nanoTime()
                val loaded = LocalArchiveImageReader.readBytes(uri)
                val dtMs = (System.nanoTime() - t0) / 1_000_000.0
                assertNotNull(loaded)
                assertEquals(pageBytes.size, loaded.size)
                cbzReadSamples += dtMs
            }
            printMetric("local_cbz_read_page", cbzReadSamples)

            val tallPath = tempDir.resolve("tall-strip-800x12000.png")
            val tallBytes = encodeSamplePng(800, 12_000, seed = 7)
            Files.write(tallPath, tallBytes)
            val planned = planVerticalTiles(800, 12_000, TILE_HEIGHT_PX, DECODE_MAX_SIDE)
            assertTrue(planned.size >= 6, "预期至少切出 6 片，实际 ${planned.size}")

            val tallUri = tallPath.toUri().toString()
            val coldDecodeSamples = mutableListOf<Double>()
            val warmDecodeSamples = mutableListOf<Double>()
            runBlocking {
                repeat(5) {
                    ImageCache.clearAllForTest()
                    val t0 = System.nanoTime()
                    val payload = ImageCache.loadTiles(
                        url = tallUri,
                        foreground = true,
                        mediaAccess = MediaAccess.TRUSTED_LOCAL,
                    )
                    coldDecodeSamples += (System.nanoTime() - t0) / 1_000_000.0
                    assertNotNull(payload)
                    assertEquals(planned.size, payload.tiles.size)

                    val t1 = System.nanoTime()
                    val cached = ImageCache.loadTiles(
                        url = tallUri,
                        foreground = true,
                        mediaAccess = MediaAccess.TRUSTED_LOCAL,
                    )
                    warmDecodeSamples += (System.nanoTime() - t1) / 1_000_000.0
                    assertNotNull(cached)
                    assertEquals(planned.size, cached.tiles.size)
                }
            }
            printMetric("tall_strip_800x12000_cold_tile_decode", coldDecodeSamples)
            printMetric("tall_strip_800x12000_warm_cache_hit", warmDecodeSamples)
        } finally {
            ImageCache.clearAllForTest()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `benchmark l2 disk cache write read and eviction`() {
        requirePerfMode()
        val cacheDir = Files.createTempDirectory("gamanga-perf-l2-")
        val prevOverride = PageDiskCache.dirOverride
        val prevMax = PageDiskCache.maxBytes()
        try {
            PageDiskCache.dirOverride = cacheDir
            PageDiskCache.setMaxMb(50)
            val payload = ByteArray(150 * 1024) { (it % 251).toByte() }
            val urls = (1..20).map { "https://example.invalid/perf/page-$it.webp" }

            val writeSamples = mutableListOf<Double>()
            for (url in urls) {
                val t0 = System.nanoTime()
                PageDiskCache.put(url, payload)
                writeSamples += (System.nanoTime() - t0) / 1_000_000.0
            }
            printMetric("l2_disk_cache_write_150kb", writeSamples)

            val readSamples = mutableListOf<Double>()
            for (url in urls) {
                val t0 = System.nanoTime()
                val got = PageDiskCache.get(url)
                readSamples += (System.nanoTime() - t0) / 1_000_000.0
                assertNotNull(got)
                assertEquals(payload.size, got.size)
            }
            printMetric("l2_disk_cache_read_150kb", readSamples)

            val entries = (1..2000).map {
                DiskCacheEntry(name = "f-$it.img", size = 300_000L, lastModifiedMillis = it.toLong())
            }
            val evictSamples = mutableListOf<Double>()
            repeat(10) {
                val t0 = System.nanoTime()
                val victims = selectEvictions(entries, maxBytes = 500L * 1024 * 1024)
                evictSamples += (System.nanoTime() - t0) / 1_000_000.0
                assertTrue(victims.isNotEmpty())
            }
            printMetric("l2_lru_select_evictions_2000", evictSamples)
        } finally {
            PageDiskCache.dirOverride = prevOverride
            PageDiskCache.setMaxBytes(prevMax)
            cacheDir.toFile().deleteRecursively()
        }
    }
}
