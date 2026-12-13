package app.gamanga.desktop.core.upscale

import app.gamanga.desktop.core.translate.AiTranslateClient
import app.gamanga.desktop.core.translate.AiTranslateSettings
import app.gamanga.desktop.core.translate.GpuCrashSentinel
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.core.translate.LocalOcrSettings
import app.gamanga.desktop.core.translate.PluginDownloadMirror
import app.gamanga.desktop.core.translate.computeContinuousPrefetchPages
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.reader.paceAutoScrollFrame
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MangaUpscaleTest {

    @Test
    fun catalogContainsSpanAndRealCuganWithValidSha256() {
        assertEquals(2, MangaUpscalePluginCatalog.specs.size)
        val ids = MangaUpscalePluginCatalog.specs.map { it.id }.toSet()
        assertEquals(setOf(UpscaleModelId.SPAN_2X, UpscaleModelId.REAL_CUGAN_2X), ids)

        val shaRegex = Regex("^[0-9a-f]{64}$")
        MangaUpscalePluginCatalog.specs.forEach { spec ->
            assertTrue(shaRegex.matches(spec.artifact.sha256), "invalid sha256 for ${spec.id}")
            val domesticUrls = MangaUpscalePluginCatalog.resolveDownloadUrls(
                spec.artifact,
                PluginDownloadMirror.DOMESTIC_FIRST,
            )
            assertEquals(2, domesticUrls.size)
            assertTrue(domesticUrls[0].startsWith("https://hf-mirror.com/"))
            assertTrue(domesticUrls[1].startsWith("https://huggingface.co/"))
        }
    }

    @Test
    fun range255FlagMatchesModelConventions() {
        assertFalse(UpscaleModelId.SPAN_2X.range255)
        assertTrue(UpscaleModelId.SPAN_2X.directMlCompatible)
        assertTrue(UpscaleModelId.REAL_CUGAN_2X.range255)
        assertTrue(UpscaleModelId.REAL_CUGAN_2X.directMlCompatible)
        assertEquals(UpscaleModelId.SPAN_2X, UpscaleModelId.of("span_2x"))
        assertEquals(UpscaleModelId.REAL_CUGAN_2X, UpscaleModelId.of("real_cugan_2x"))
        assertEquals(UpscaleModelId.SPAN_2X, UpscaleModelId.of("unknown"))
    }

    @Test
    fun upscalePrefetchTargetsNextUncachedPage() {
        assertEquals(listOf(1), MangaUpscaleService.computePrefetchPages(listOf(0), 5, emptySet(), 1))
        assertEquals(emptyList(), MangaUpscaleService.computePrefetchPages(listOf(0), 5, setOf(1), 1))
        assertEquals(listOf(2, 3), MangaUpscaleService.computePrefetchPages(listOf(0, 1), 5, emptySet(), 2))
        assertEquals(emptyList(), MangaUpscaleService.computePrefetchPages(listOf(4), 5, emptySet(), 1))
    }

    @Test
    fun shouldUpscaleImageRespectsResolutionAndWebtoonRules() {
        // 典型低清漫画页：值得超分
        assertTrue(MangaUpscaleService.shouldUpscaleImage(800, 1150))
        // 典型韩漫/条漫竖条图（窄但高）：允许超分
        assertTrue(MangaUpscaleService.shouldUpscaleImage(720, 3200))
        // 过小图标：跳过
        assertFalse(MangaUpscaleService.shouldUpscaleImage(48, 48))
        // 已经高清的大图（短边 > 1400）：跳过
        assertFalse(MangaUpscaleService.shouldUpscaleImage(1600, 2200))
        // 像素超限的普通宽图：跳过
        assertFalse(MangaUpscaleService.shouldUpscaleImage(1400, 2500))
    }

    @Test
    fun continuousPrefetchMaintainsTwoPageBufferAndReplenishesByTwo() {
        // 第 1 页，后面留存 0 页 (< 2) -> 立即并发补齐第 2、3 页
        assertEquals(
            listOf(1, 2),
            computeContinuousPrefetchPages(listOf(0), 10, emptySet(), setOf(0), emptySet(), 2, 2),
        )
        // 翻到第 2 页，仅剩第 3 页在缓冲 (1 < 2) -> 立即并发补齐第 4、5 页
        assertEquals(
            listOf(3, 4),
            computeContinuousPrefetchPages(listOf(1), 10, setOf(0, 1, 2), emptySet(), emptySet(), 2, 2),
        )
        // 翻到第 3 页，后面还有第 4、5 页 (2 >= 2) -> 不重复补页
        assertEquals(
            emptyList(),
            computeContinuousPrefetchPages(listOf(2), 10, setOf(0, 1, 2, 3), setOf(4), emptySet(), 2, 2),
        )
        // 翻到第 4 页，仅剩第 5 页 (1 < 2) -> 再并发补齐第 6、7 页
        assertEquals(
            listOf(5, 6),
            computeContinuousPrefetchPages(listOf(3), 10, setOf(0, 1, 2, 3, 4), emptySet(), emptySet(), 2, 2),
        )
        // 跳过失败页不陷入死循环
        assertEquals(
            listOf(2, 3),
            computeContinuousPrefetchPages(listOf(0), 10, setOf(0), emptySet(), setOf(1), 2, 2),
        )
    }

    @Test
    fun parseUpscaleResponseHandlesSuccessAndError() {
        val outFile = File("out.png")
        val okJson = """{"ok":true,"provider":"directml","elapsed_ms":142,"output_width":1600,"output_height":2300}"""
        val report = LocalOcrClient.parseUpscaleResponse(okJson, outFile)
        assertEquals("directml", report.providerUsed)
        assertEquals(142L, report.elapsedMs)
        assertEquals(1600, report.width)
        assertEquals(2300, report.height)

        val errJson = """{"ok":false,"error":"model not found"}"""
        assertFailsWith<IllegalStateException> {
            LocalOcrClient.parseUpscaleResponse(errJson, outFile)
        }
    }

    @Test
    fun repetitionLoopDetectorCatchesDegenerateStreamAndRespects15kBudget() {
        assertEquals(15_000, AiTranslateClient.MAX_OUTPUT_TOKENS)
        val normalJson = """{"1":"你好，今天天气真不错！","2":"快走吧，要迟到了！","3":"等等我啊，别跑那么快！","4":"前面就是学校了。","5":"呼……总算赶上了。"}"""
        assertNull(AiTranslateClient.detectRepetitionLoop(normalJson))

        val degenerate = """{"1":"喂，等等","2":"〜る""" + "〜る".repeat(90)
        val cutAt = AiTranslateClient.detectRepetitionLoop(degenerate)
        assertNotNull(cutAt)
        assertTrue(cutAt < degenerate.length - 100)
    }

    @Test
    fun autoScrollFramePacingPreservesTrueSpeedAcrossFpsDropsAndClampsSevereStalls() {
        // 1. 严重单帧卡顿（70ms）限幅至 36ms，剩余存入追赶池并柔和消化
        val avg60 = 1.0 / 60.0
        val hitch = paceAutoScrollFrame(rawDtSec = 0.070, avgDtSec = avg60, debtSec = 0.0)
        assertEquals(0.036, hitch.effectiveDtSec, 1e-6)
        assertEquals(0.034, hitch.nextDebtSec, 1e-6)

        val recover = paceAutoScrollFrame(rawDtSec = avg60, avgDtSec = hitch.nextAvgDtSec, debtSec = hitch.nextDebtSec)
        assertTrue(recover.effectiveDtSec > avg60 && recover.effectiveDtSec <= avg60 * 1.15)
        assertTrue(recover.nextDebtSec < hitch.nextDebtSec)

        // 2. 144Hz 高刷屏在超分期间掉到 40 FPS（25ms）持续 1 秒：总推进时间必须保持 ~1.0s（不掉速、不震荡）
        var avg = 1.0 / 144.0
        var debt = 0.0
        var totalEff = 0.0
        repeat(40) {
            val step = paceAutoScrollFrame(rawDtSec = 0.025, avgDtSec = avg, debtSec = debt)
            totalEff += step.effectiveDtSec
            avg = step.nextAvgDtSec
            debt = step.nextDebtSec
        }
        assertEquals(1.0, totalEff, 0.02, "sustained 40fps on 144Hz monitor must preserve 1.0x wall-clock speed")

        // 3. 帧率从 30 FPS 瞬时恢复到 144Hz：不出现 1.8x 飙速，且 avgDt 正常回落
        val snapBack = paceAutoScrollFrame(rawDtSec = 1.0 / 144.0, avgDtSec = 1.0 / 30.0, debtSec = 0.0)
        assertEquals(1.0 / 144.0, snapBack.effectiveDtSec, 1e-6)
        assertTrue(snapBack.nextAvgDtSec < 1.0 / 30.0)
    }

    @Test
    fun gpuCrashSentinelTripsCpuSafeModeAfterInterruptedGpuCallAndResetsCleanly() {
        val dir = Files.createTempDirectory("gamanga-gpu-sentinel-test").toFile()
        try {
            // 1. Clean session: GPU allowed, first call arms inflight flag
            val s1 = GpuCrashSentinel(dir)
            assertFalse(s1.isCpuSafeMode())
            assertTrue(s1.effectiveGpu(true))
            val armed = s1.beginGpuCall(true)
            assertTrue(armed)
            assertTrue(File(dir, "gpu_inflight.flag").isFile)

            // 2. Simulate hard native crash before endGpuCall -> next startup trips CPU safe mode
            val s2 = GpuCrashSentinel(dir)
            assertTrue(s2.isCpuSafeMode())
            assertFalse(s2.effectiveGpu(true))
            assertFalse(File(dir, "gpu_inflight.flag").isFile)
            assertTrue(File(dir, "gpu_safe_mode.flag").isFile)

            // 3. Subsequent startup remains in CPU safe mode until explicitly reset
            val s3 = GpuCrashSentinel(dir)
            assertTrue(s3.isCpuSafeMode())
            s3.resetSafeMode()
            assertFalse(s3.isCpuSafeMode())
            assertTrue(s3.effectiveGpu(true))

            // 4. Verified DirectML call clears inflight flag and skips disk I/O on subsequent calls
            val armed2 = s3.beginGpuCall(true)
            assertTrue(armed2)
            s3.endGpuCall(armed = armed2, usedDirectMl = true)
            assertFalse(File(dir, "gpu_inflight.flag").isFile)
            assertFalse(s3.beginGpuCall(true))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun localOcrCanActivateRespectsAiTranslateMasterToggle() {
        val disabledAi = AiTranslateSettings(enabled = false)
        val enabledOcr = LocalOcrSettings(enabled = true)
        assertFalse(LocalOcrClient.canActivate(aiSettings = disabledAi, ocrSettings = enabledOcr))
    }

    @Test
    fun upscaleStatusKeySeparatesModelsAndClearCacheResetsStatus() {
        val k1 = MangaUpscaleService.statusKey("https://example.com/1.webp", UpscaleModelId.SPAN_2X)
        val k2 = MangaUpscaleService.statusKey("https://example.com/1.webp", UpscaleModelId.REAL_CUGAN_2X)
        assertTrue(k1 != k2)
        MangaUpscaleService.clearCache()
        assertTrue(MangaUpscaleService.pageStatus.value.isEmpty())
    }

    @Test
    fun forceDownscaleTargetBoundsOversizedBlurryPdfPagesSafely() {
        val target = MangaUpscaleService.computeForceDownscaleTarget(4096, 3200)
        assertNotNull(target)
        assertTrue(maxOf(target.first, target.second) <= 1920)
        assertTrue(target.first.toLong() * target.second.toLong() <= 2_600_000L)
        assertNull(MangaUpscaleService.computeForceDownscaleTarget(1200, 1600))
    }

    @Test
    fun upscaleTileSizeSelects512ForGpuAnd256ForCpu() {
        assertEquals(512, LocalOcrClient.resolveUpscaleTileSize(effectiveGpu = true, requestedTileSize = 0))
        assertEquals(256, LocalOcrClient.resolveUpscaleTileSize(effectiveGpu = false, requestedTileSize = 0))
        assertEquals(384, LocalOcrClient.resolveUpscaleTileSize(effectiveGpu = true, requestedTileSize = 384))
    }

    @Test
    fun decodePayloadForUpscaleFileSupportsZeroDecodeGrgbaAndLegacyPng() {
        val dir = Files.createTempDirectory("gamanga-grgba-decode-test").toFile()
        try {
            val w = 4
            val h = 3
            val rawFile = File(dir, "sample.grgba")
            val buf = ByteBuffer.allocate(16 + w * h * 4).order(ByteOrder.LITTLE_ENDIAN)
            buf.put('G'.code.toByte()).put('R'.code.toByte()).put('G'.code.toByte()).put('B'.code.toByte())
            buf.putInt(w).putInt(h).putInt(1)
            repeat(w * h) {
                buf.put(120.toByte()).put(80.toByte()).put(200.toByte()).put(255.toByte())
            }
            rawFile.writeBytes(buf.array())

            val rawPayload = ImageCache.decodePayloadForUpscaleFile(
                file = rawFile,
                maxSide = 4096,
                maxPixels = 16_000_000L,
                allowVerticalTiling = false,
            )
            assertEquals(1, rawPayload.tiles.size)
            assertEquals(w, rawPayload.primary.width)
            assertEquals(h, rawPayload.primary.height)

            // 模拟旧版 DLL 忽略 .grgba 扩展名仍写 PNG 的向后兼容场景
            val legacyFile = File(dir, "legacy.grgba")
            val pngBytes = org.jetbrains.skia.Surface.makeRasterN32Premul(6, 5).use { surface ->
                surface.makeImageSnapshot().use { snap ->
                    snap.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.use { it.bytes }
                }
            }
            legacyFile.writeBytes(pngBytes)
            val pngPayload = ImageCache.decodePayloadForUpscaleFile(
                file = legacyFile,
                maxSide = 4096,
                maxPixels = 16_000_000L,
                allowVerticalTiling = false,
            )
            assertEquals(6, pngPayload.primary.width)
            assertEquals(5, pngPayload.primary.height)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun gpuCrashSentinelHandlesConcurrentArmedCallsSafely() {
        val dir = Files.createTempDirectory("gamanga-gpu-sentinel-concurrent").toFile()
        try {
            val sentinel = GpuCrashSentinel(dir)
            val a1 = sentinel.beginGpuCall(true)
            val a2 = sentinel.beginGpuCall(true)
            assertTrue(a1 && a2)
            assertTrue(File(dir, "gpu_inflight.flag").isFile)

            // 第 1 路以非 DirectML 结束时，第 2 路仍在飞，不能提前删掉 inflight 标记
            sentinel.endGpuCall(armed = a1, usedDirectMl = false)
            assertTrue(File(dir, "gpu_inflight.flag").isFile)

            // 第 2 路完成后再清除 inflight 标记
            sentinel.endGpuCall(armed = a2, usedDirectMl = true)
            assertFalse(File(dir, "gpu_inflight.flag").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun highResComputeDownscaleTargetCapsMemorySafely() {
        // 4096×3200 高清糊图直接安全预降采样至 ≤ 1920 长边且 ≤ 260 万像素
        val target = MangaUpscaleService.computeForceDownscaleTarget(4096, 3200)
        assertNotNull(target)
        assertTrue(maxOf(target.first, target.second) <= 1920)
        assertTrue(target.first.toLong() * target.second.toLong() <= 2_600_000L)

        // 1600×1600 虽超 shortSide 阈值但像素在安全上限内，无需预降采样
        assertNull(MangaUpscaleService.computeForceDownscaleTarget(1600, 1600))
    }
}
