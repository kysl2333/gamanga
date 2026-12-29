package app.gamanga.desktop.core.upscale

import app.gamanga.desktop.core.translate.AiTranslateClient
import app.gamanga.desktop.core.translate.AiTranslateSettings
import app.gamanga.desktop.core.translate.GpuCrashSentinel
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.core.translate.LocalOcrSettings
import androidx.compose.ui.graphics.toComposeImageBitmap
import app.gamanga.desktop.core.translate.PluginDownloadMirror
import app.gamanga.desktop.core.translate.computeContinuousPrefetchPages
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.reader.paceAutoScrollFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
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
    fun catalogContainsTwoAiModelsWithValidSha256AndMirrors() {
        assertEquals(2, MangaUpscalePluginCatalog.specs.size)
        val ids = MangaUpscalePluginCatalog.specs.map { it.id }.toSet()
        assertEquals(
            setOf(
                UpscaleModelId.ARTCNN_C4F32_2X,
                UpscaleModelId.REAL_CUGAN_2X,
            ),
            ids,
        )

        val shaRegex = Regex("^[0-9a-f]{64}$")
        MangaUpscalePluginCatalog.specs.forEach { spec ->
            assertTrue(shaRegex.matches(spec.artifact.sha256), "invalid sha256 for ${spec.id}")
            assertTrue(MangaUpscalePluginCatalog.isSpecAutoDownloadable(spec))
        }

        val artDomestic = MangaUpscalePluginCatalog.resolveDownloadUrls(
            MangaUpscalePluginCatalog.specOf(UpscaleModelId.ARTCNN_C4F32_2X).artifact,
            PluginDownloadMirror.DOMESTIC_FIRST,
        )
        assertEquals(3, artDomestic.size)
        assertTrue(artDomestic[0].startsWith("https://gh-proxy.com/"))
        assertTrue(artDomestic[1].startsWith("https://ghproxy.net/"))
        assertTrue(artDomestic[2].startsWith("https://github.com/"))

        val artOfficial = MangaUpscalePluginCatalog.resolveDownloadUrls(
            MangaUpscalePluginCatalog.specOf(UpscaleModelId.ARTCNN_C4F32_2X).artifact,
            PluginDownloadMirror.OFFICIAL_HF,
        )
        assertEquals(3, artOfficial.size)
        assertTrue(artOfficial[0].startsWith("https://github.com/"))
        assertTrue(artOfficial[1].startsWith("https://gh-proxy.com/"))
        assertTrue(artOfficial[2].startsWith("https://ghproxy.net/"))
    }

    @Test
    fun range255FlagMatchesModelConventionsAndLegacyIdsMigrateToArtCnn() {
        assertFalse(UpscaleModelId.ARTCNN_C4F32_2X.range255)
        assertTrue(UpscaleModelId.ARTCNN_C4F32_2X.isUltraLight)
        assertEquals("轻量", UpscaleModelId.ARTCNN_C4F32_2X.shortLabel)
        assertTrue(UpscaleModelId.REAL_CUGAN_2X.range255)
        assertEquals(UpscaleModelId.ARTCNN_C4F32_2X, UpscaleModelId.of("artcnn_c4f32_2x"))
        assertEquals(UpscaleModelId.REAL_CUGAN_2X, UpscaleModelId.of("real_cugan_2x"))
        assertEquals(UpscaleModelId.ARTCNN_C4F32_2X, UpscaleModelId.of("edge_span_2x"))
        assertEquals(UpscaleModelId.ARTCNN_C4F32_2X, UpscaleModelId.of("span_2x"))
        assertEquals(UpscaleModelId.ARTCNN_C4F32_2X, UpscaleModelId.of("fsr_realtime"))
        assertEquals(UpscaleModelId.ARTCNN_C4F32_2X, UpscaleModelId.of("unknown"))
    }

    @Test
    fun shouldPreferIsolatedWorkerProcessOnWindowsWhenWorkerAndOrtExist() {
        val dir = Files.createTempDirectory("gamanga-isolated-worker-test-").toFile()
        try {
            val workerExe = File(dir, "gamanga-ocr-worker.exe").apply { writeBytes(byteArrayOf(1)) }
            val ortDll = File(dir, "onnxruntime.dll").apply { writeBytes(byteArrayOf(2)) }

            assertTrue(
                app.gamanga.desktop.core.translate.LocalOcrNativeBridge.shouldPreferIsolatedWorkerProcess(
                    binDir = dir,
                    isWindowsHost = true,
                    inProcessOverride = null,
                ),
            )
            assertFalse(
                app.gamanga.desktop.core.translate.LocalOcrNativeBridge.shouldPreferIsolatedWorkerProcess(
                    binDir = dir,
                    isWindowsHost = true,
                    inProcessOverride = "true",
                ),
            )
            assertFalse(
                app.gamanga.desktop.core.translate.LocalOcrNativeBridge.shouldPreferIsolatedWorkerProcess(
                    binDir = dir,
                    isWindowsHost = false,
                    inProcessOverride = null,
                ),
            )
            assertTrue(workerExe.delete())
            assertFalse(
                app.gamanga.desktop.core.translate.LocalOcrNativeBridge.shouldPreferIsolatedWorkerProcess(
                    binDir = dir,
                    isWindowsHost = true,
                    inProcessOverride = null,
                ),
            )
            assertTrue(ortDll.isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resolveCoreLibraryFilePrefersAiCoreDirPropertyAndRejectsUnc() {
        val dir = Files.createTempDirectory("gamanga-ai-dir-test-").toFile()
        val prevProp = System.getProperty("gamanga.aiCoreDir")
        try {
            val overrideDir = File(dir, "override").apply { mkdirs() }
            val overrideDll = File(overrideDir, "gamanga_ai_core.dll").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val fallbackDir = File(dir, "fallback").apply { mkdirs() }

            System.setProperty("gamanga.aiCoreDir", overrideDir.absolutePath)
            val resolved = app.gamanga.desktop.core.translate.LocalOcrNativeBridge.resolveCoreLibraryFile(fallbackDir)
            assertEquals(overrideDll.canonicalPath, resolved.canonicalPath)

            System.setProperty("gamanga.aiCoreDir", "\\\\server\\share\\bin")
            val uncFallback = app.gamanga.desktop.core.translate.LocalOcrNativeBridge.resolveCoreLibraryFile(fallbackDir)
            assertFalse(uncFallback.path.startsWith("\\\\"))

            System.setProperty("gamanga.aiCoreDir", "\\/server\\share\\bin")
            val mixedSlashFallback = app.gamanga.desktop.core.translate.LocalOcrNativeBridge.resolveCoreLibraryFile(fallbackDir)
            assertFalse(mixedSlashFallback.path.startsWith("\\\\"))
            assertFalse(mixedSlashFallback.path.startsWith("\\/"))
        } finally {
            if (prevProp == null) {
                System.clearProperty("gamanga.aiCoreDir")
            } else {
                System.setProperty("gamanga.aiCoreDir", prevProp)
            }
            dir.deleteRecursively()
        }
    }

    @Test
    fun ultraLightModelsKeepLargeTileAndSkipLowVramPacingOn2GbIgpu() {
        val mib = 1024L * 1024L
        val d = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = false,
            availableVramBytes = 1200L * mib,
            dedicatedTotalBytes = 2048L * mib,
            isUltraLight = true,
        )
        assertTrue(d.useGpu)
        assertEquals(640, d.tileSize)
        assertFalse(d.lowVramPacing)
        assertFalse(d.vramFallback)

        val mid = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = false,
            availableVramBytes = 600L * mib,
            dedicatedTotalBytes = 2048L * mib,
            isUltraLight = true,
        )
        assertTrue(mid.useGpu)
        assertEquals(512, mid.tileSize)
        assertFalse(mid.lowVramPacing)

        val uma = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = false,
            availableVramBytes = 4096L * mib,
            dedicatedTotalBytes = 128L * mib,
            isUltraLight = true,
        )
        assertTrue(uma.useGpu)
        assertEquals(512, uma.tileSize)
        assertFalse(uma.lowVramPacing)

        val umaStarved = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = false,
            availableVramBytes = 200L * mib,
            dedicatedTotalBytes = 128L * mib,
            isUltraLight = true,
        )
        assertFalse(umaStarved.useGpu)
        assertTrue(umaStarved.vramFallback)
        assertTrue(umaStarved.allowCpuFallback)

        val tight = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = false,
            availableVramBytes = 400L * mib,
            dedicatedTotalBytes = 2048L * mib,
            isUltraLight = true,
        )
        assertTrue(tight.useGpu)
        assertEquals(384, tight.tileSize)
        assertFalse(tight.lowVramPacing)

        val oom = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = false,
            availableVramBytes = 200L * mib,
            dedicatedTotalBytes = 2048L * mib,
            isUltraLight = true,
        )
        assertFalse(oom.useGpu)
        assertTrue(oom.vramFallback)
    }

    @Test
    fun realCuganVramCooldownDoesNotBlockUltraLightArtCnnGpu() {
        try {
            LocalOcrClient.resetUpscaleVramCooldownForTest()
            val cuganMinMb = LocalOcrClient.requiredMinVramMb(range255 = true, isUltraLight = false)
            val artCnnMinMb = LocalOcrClient.requiredMinVramMb(range255 = false, isUltraLight = true)
            assertTrue(cuganMinMb > artCnnMinMb)

            LocalOcrClient.recordUpscaleVramFallbackForTest(cooldownMs = 30_000L, requiredMinMb = cuganMinMb, availableVramMb = 800L)
            assertTrue(LocalOcrClient.isUpscaleVramConstrained(requiredMinMb = cuganMinMb))
            assertFalse(LocalOcrClient.isUpscaleVramConstrained(requiredMinMb = artCnnMinMb))
        } finally {
            LocalOcrClient.resetUpscaleVramCooldownForTest()
        }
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

            // 4. Subsequent GPU calls continue arming inflight flag so mid-session TDR crashes still trip safe mode
            val armed2 = s3.beginGpuCall(true)
            assertTrue(armed2)
            s3.endGpuCall(armed = armed2, usedGpu = true)
            assertFalse(File(dir, "gpu_inflight.flag").isFile)
            val armed3 = s3.beginGpuCall(true)
            assertTrue(armed3)
            assertTrue(File(dir, "gpu_inflight.flag").isFile)
            s3.endGpuCall(armed = armed3, usedGpu = true)
            assertFalse(File(dir, "gpu_inflight.flag").isFile)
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
        val k1 = MangaUpscaleService.statusKey("https://example.com/1.webp", UpscaleModelId.ARTCNN_C4F32_2X)
        val k2 = MangaUpscaleService.statusKey("https://example.com/1.webp", UpscaleModelId.REAL_CUGAN_2X)
        val kAuthA = MangaUpscaleService.statusKey(
            "https://example.com/1.webp",
            UpscaleModelId.ARTCNN_C4F32_2X,
            headers = mapOf("Authorization" to "Bearer token-alpha"),
        )
        val kAuthB = MangaUpscaleService.statusKey(
            "https://example.com/1.webp",
            UpscaleModelId.ARTCNN_C4F32_2X,
            headers = mapOf("Authorization" to "Bearer token-beta"),
        )
        assertTrue(k1 != k2)
        assertTrue(kAuthA != kAuthB)
        assertTrue(k1 != kAuthA)
        assertFalse(kAuthA.contains("token-alpha"))
        val ckA = MangaUpscaleService.cacheKey(
            "https://example.com/1.webp",
            UpscaleModelId.ARTCNN_C4F32_2X,
            allowVerticalTiling = false,
            headers = mapOf("Authorization" to "Bearer token-alpha"),
            generation = 1L,
        )
        val ckB = MangaUpscaleService.cacheKey(
            "https://example.com/1.webp",
            UpscaleModelId.ARTCNN_C4F32_2X,
            allowVerticalTiling = false,
            headers = mapOf("Authorization" to "Bearer token-beta"),
            generation = 1L,
        )
        val ckGen2 = MangaUpscaleService.cacheKey(
            "https://example.com/1.webp",
            UpscaleModelId.ARTCNN_C4F32_2X,
            allowVerticalTiling = false,
            headers = mapOf("Authorization" to "Bearer token-alpha"),
            generation = 2L,
        )
        assertTrue(ckA != ckB)
        assertTrue(ckA != ckGen2)
        assertFalse(ckA.contains("token-alpha"))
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
    fun upscaleTileSizeSelectsVramSafeDefaultsPerModelAndDevice() {
        assertEquals(512, LocalOcrClient.resolveUpscaleTileSize(effectiveGpu = true, requestedTileSize = 0, range255 = false))
        assertEquals(384, LocalOcrClient.resolveUpscaleTileSize(effectiveGpu = true, requestedTileSize = 0, range255 = true))
        assertEquals(256, LocalOcrClient.resolveUpscaleTileSize(effectiveGpu = false, requestedTileSize = 0, range255 = false))
        assertEquals(256, LocalOcrClient.resolveUpscaleTileSize(effectiveGpu = false, requestedTileSize = 0, range255 = true))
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

            // 第 1 路以非 GPU 结束时，第 2 路仍在飞，不能提前删掉 inflight 标记
            sentinel.endGpuCall(armed = a1, usedGpu = false)
            assertTrue(File(dir, "gpu_inflight.flag").isFile)

            // 第 2 路完成后再清除 inflight 标记
            sentinel.endGpuCall(armed = a2, usedGpu = true)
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

    @Test
    fun parseUpscaleMemResponseAndRawRgbaDecodeWorkZeroDisk() {
        val w = 4
        val h = 3
        val rgba = ByteArray(w * h * 4) { idx -> if (idx % 4 == 3) 255.toByte() else 120.toByte() }
        val json = """{"ok":true,"provider":"directml","elapsed_ms":88,"output_width":4,"output_height":3,"input_width":2,"input_height":2,"downscaled_from_width":4096,"downscaled_from_height":3200}"""
        val report = LocalOcrClient.parseUpscaleMemResponse(json, rgba)
        assertEquals("directml", report.providerUsed)
        assertEquals(88L, report.elapsedMs)
        assertEquals(4, report.width)
        assertEquals(3, report.height)
        assertEquals(2, report.inputWidth)
        assertEquals(2, report.inputHeight)
        assertEquals(4096 to 3200, report.downscaledFrom)

        val payload = ImageCache.decodePayloadFromRawRgba(
            rgbaBytes = report.rgbaBytes,
            width = report.width,
            height = report.height,
            maxSide = 4096,
            maxPixels = 16_000_000L,
            allowVerticalTiling = false,
        )
        assertEquals(4, payload.primary.width)
        assertEquals(3, payload.primary.height)

        // 截断或空缓冲必须被拦截
        assertFailsWith<IllegalStateException> {
            LocalOcrClient.parseUpscaleMemResponse(json, ByteArray(4))
        }
    }

    @Test
    fun parseAnalyzeResponsePropagatesNativeInkColorArgb() {
        val raw = """{"ok":true,"provider":"directml","elapsed_ms":42,"regions":[{"index":1,"kind":"dialogue","box":[0.1,0.2,0.5,0.4],"text":"テスト","confidence":0.98,"is_white_bubble":false,"ink_color_argb":-459780}]}"""
        val report = LocalOcrClient.parseAnalyzeResponse(raw)
        assertEquals(1, report.regions.size)
        val region = report.regions.first()
        assertEquals(-459780, region.inkColorArgb)

        val merged = AiTranslateClient.mergeOcrTranslations(report.regions, """{"1":"测试"}""")
        assertEquals(1, merged.size)
        assertEquals(-459780, merged.first().inkColorArgb)
        assertTrue(merged.first().inkColorFromNative)
    }

    @Test
    fun osrFrameConverterZeroCopyBgraProducesMatchingBitmap() {
        val w = 3
        val h = 2
        val bgra = ByteBuffer.allocate(w * h * 4)
        // Pixel (0,0): B=10, G=20, R=30, A=255
        bgra.put(10).put(20).put(30).put(255.toByte())
        repeat(w * h - 1) {
            bgra.put(200.toByte()).put(150.toByte()).put(100.toByte()).put(255.toByte())
        }
        bgra.flip()
        val bmp = app.gamanga.desktop.core.webview.OsrFrameConverter.convertToImageBitmap(bgra, w, h)
        assertEquals(w, bmp.width)
        assertEquals(h, bmp.height)
    }

    @Test
    fun isGpuProviderLabelRecognizesAllSupportedGpuBackends() {
        assertTrue(LocalOcrClient.isGpuProviderLabel("directml"))
        assertTrue(LocalOcrClient.isGpuProviderLabel("directml+cpu"))
        assertTrue(LocalOcrClient.isGpuProviderLabel("WebGPU"))
        assertTrue(LocalOcrClient.isGpuProviderLabel("webgpu+cpu"))
        assertTrue(LocalOcrClient.isGpuProviderLabel("nvrtx"))
        assertTrue(LocalOcrClient.isGpuProviderLabel("nvrtx+cpu"))
        assertTrue(LocalOcrClient.isGpuProviderLabel("nvrtx+directml"))
        assertTrue(LocalOcrClient.isGpuProviderLabel("nvrtx+directml+cpu"))
        assertTrue(LocalOcrClient.isGpuProviderLabel("cpu+webgpu"))
        assertFalse(LocalOcrClient.isGpuProviderLabel("webgpu_err"))
        assertFalse(LocalOcrClient.isGpuProviderLabel("cpu"))
        assertFalse(LocalOcrClient.isGpuProviderLabel(""))
        assertFalse(LocalOcrClient.isGpuProviderLabel(null))
    }

    @Test
    fun computeForceDownscaleTargetHandlesExtremeTallWebtoon() {
        val target = MangaUpscaleService.computeForceDownscaleTarget(800, 25_000)
        assertNotNull(target)
        assertEquals(61, target.first)
        assertTrue(target.second <= 1920, "超长条漫缩放后长边必须不超过 1920，实际=${target.second}")
    }

    @Test
    fun decideUpscaleExecutionGuardsAgainstExternalVramExhaustion() {
        val mib = 1024L * 1024L
        // 1. Real-CUGAN 2x (range255=true): < 1024 MiB -> CPU fallback
        val cuganLow = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = true,
            availableVramBytes = 320L * mib,
        )
        assertFalse(cuganLow.useGpu)
        assertTrue(cuganLow.vramFallback)
        assertEquals(256, cuganLow.tileSize)
        assertEquals(320L, cuganLow.availableVramMb)

        // 2. Real-CUGAN 2x: 1024..1791 MiB -> GPU with reduced 256 tile
        val cuganTight = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = true,
            availableVramBytes = 1400L * mib,
        )
        assertTrue(cuganTight.useGpu)
        assertFalse(cuganTight.vramFallback)
        assertEquals(256, cuganTight.tileSize)

        // 3. Real-CUGAN 2x: >= 1792 MiB -> GPU with full 384 tile
        val cuganPlenty = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = true,
            availableVramBytes = 4096L * mib,
        )
        assertTrue(cuganPlenty.useGpu)
        assertFalse(cuganPlenty.vramFallback)
        assertEquals(384, cuganPlenty.tileSize)

        // 4. SPAN 2x (range255=false): < 640 MiB -> CPU fallback; 800 MiB -> GPU 384; 2048 MiB -> GPU 512
        val spanLow = LocalOcrClient.decideUpscaleExecution(true, 0, false, 400L * mib)
        assertFalse(spanLow.useGpu)
        assertTrue(spanLow.vramFallback)
        assertEquals(256, spanLow.tileSize)

        val spanTight = LocalOcrClient.decideUpscaleExecution(true, 0, false, 800L * mib)
        assertTrue(spanTight.useGpu)
        assertEquals(384, spanTight.tileSize)

        val spanPlenty = LocalOcrClient.decideUpscaleExecution(true, 0, false, 2048L * mib)
        assertTrue(spanPlenty.useGpu)
        assertEquals(512, spanPlenty.tileSize)

        // 5. Cooldown active forces CPU fallback even if DXGI briefly shows free VRAM (hides misleading high MB)
        val cooled = LocalOcrClient.decideUpscaleExecution(true, 0, true, 4096L * mib, vramCooldownActive = true)
        assertFalse(cooled.useGpu)
        assertTrue(cooled.vramFallback)
        assertNull(cooled.availableVramMb)

        // 6. iGPU/UMA carveout with healthy shared budget stays on GPU; starved shared budget throttles safely
        val umaGpu = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = true,
            availableVramBytes = 4096L * mib,
            vramCooldownActive = false,
            dedicatedTotalBytes = 512L * mib,
        )
        assertTrue(umaGpu.useGpu)
        assertFalse(umaGpu.vramFallback)
        assertEquals(192, umaGpu.tileSize)
        val umaStarved = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = true,
            availableVramBytes = 320L * mib,
            vramCooldownActive = false,
            dedicatedTotalBytes = 512L * mib,
        )
        assertFalse(umaStarved.useGpu)
        assertTrue(umaStarved.vramFallback)
        assertFalse(umaStarved.allowCpuFallback)

        // 7. User requested CPU directly -> no vramFallback flag
        val cpuRequested = LocalOcrClient.decideUpscaleExecution(false, 0, true, 100L * mib)
        assertFalse(cpuRequested.useGpu)
        assertFalse(cpuRequested.vramFallback)

        // 8. Live Windows DXGI query sanity check (must never throw; allows 0-byte dedicated UMA / virtual adapters)
        val liveVram = app.gamanga.desktop.core.Win32FfmInterop.queryPrimaryGpuVramInfo()
        if (liveVram != null) {
            assertTrue(liveVram.dedicatedTotalBytes >= 0L)
            assertTrue(liveVram.sharedSystemBytes >= 0L)
            assertTrue(liveVram.dedicatedTotalBytes > 0L || liveVram.sharedSystemBytes > 0L)
            assertTrue(liveVram.availableBytes >= 0L)
        }

        // 9. Working set trim call sanity check (must never throw)
        app.gamanga.desktop.core.Win32FfmInterop.trimCurrentProcessWorkingSet()
    }

    @Test
    fun clearCacheBlocksStaleAtomicWriteBackAndCancelsInFlightJobs() {
        MangaUpscaleService.clearCache()
        val staleGen = MangaUpscaleService.currentCacheGeneration()
        val url = "https://example.com/upscale-race.jpg"
        val key = MangaUpscaleService.cacheKey(url, UpscaleModelId.ARTCNN_C4F32_2X, allowVerticalTiling = false)
        val sKey = MangaUpscaleService.statusKey(url, UpscaleModelId.ARTCNN_C4F32_2X)
        val dummyPayload = ImageCache.decodePayloadFromRawRgba(
            rgbaBytes = ByteArray(2 * 2 * 4) { 255.toByte() },
            width = 2,
            height = 2,
            maxSide = 64,
            maxPixels = 4096L,
            allowVerticalTiling = false,
        )
        val pendingJob = kotlinx.coroutines.CompletableDeferred<app.gamanga.desktop.ui.PageBitmapPayload?>()
        MangaUpscaleService.registerInFlightForTest(key, UpscaleModelId.ARTCNN_C4F32_2X, pendingJob, staleGen)
        assertEquals(1, MangaUpscaleService.inFlightCountForTest())
        assertTrue(MangaUpscaleService.updateStatus(sKey, UpscalePageStatus.Processing, expectedCacheGen = staleGen))

        // Clearing cache bumps generation, clears status, removes and cancels stale in-flight jobs
        MangaUpscaleService.clearCache()
        assertTrue(pendingJob.isCancelled, "clearCache() must cancel stale in-flight upscale jobs")
        assertEquals(0, MangaUpscaleService.inFlightCountForTest())
        assertTrue(MangaUpscaleService.pageStatus.value.isEmpty())

        // Stale generation write-back to cache and _pageStatus must be atomically rejected
        assertFalse(MangaUpscaleService.putCacheIfFresh(key, dummyPayload, expectedCacheGen = staleGen))
        assertNull(MangaUpscaleService.peek(url, UpscaleModelId.ARTCNN_C4F32_2X, allowVerticalTiling = false))
        assertFalse(MangaUpscaleService.updateStatus(sKey, UpscalePageStatus.Applied, expectedCacheGen = staleGen))
        assertNull(MangaUpscaleService.pageStatus.value[sKey])

        // Fresh generation write-back succeeds
        val freshGen = MangaUpscaleService.currentCacheGeneration()
        assertTrue(MangaUpscaleService.putCacheIfFresh(key, dummyPayload, expectedCacheGen = freshGen))
        assertNotNull(MangaUpscaleService.peek(url, UpscaleModelId.ARTCNN_C4F32_2X, allowVerticalTiling = false))
        assertTrue(MangaUpscaleService.updateStatus(sKey, UpscalePageStatus.Applied, expectedCacheGen = freshGen))
        assertEquals(UpscalePageStatus.Applied, MangaUpscaleService.pageStatus.value[sKey])
        MangaUpscaleService.clearCache()
    }

    @Test
    fun forceDownscaleTargetPreservesSlenderAspectRatioAndBudgetChecksRejectHugeInputs() {
        val slender = MangaUpscaleService.computeForceDownscaleTarget(100, 10_000)
        assertEquals(19 to 1920, slender)

        assertTrue(MangaUpscaleService.isWithinAiDecodeBudget(4096, 4096))
        assertFalse(MangaUpscaleService.isWithinAiDecodeBudget(20_000, 1000))
        assertFalse(MangaUpscaleService.isWithinAiDecodeBudget(10_000, 10_000))
        assertFalse(MangaUpscaleService.isWithinAiDecodeBudget(0, 100))
    }

    @Test
    fun shutdownAndWaitBlocksUntilNativeUnloadLatchCompletesAndReportsFailures() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val unloadedTarget = java.util.concurrent.atomic.AtomicReference<String?>(null)
        try {
            LocalOcrClient.nativeLoadedHookForTest = { true }
            LocalOcrClient.nativeUnloadHookForTest = { target ->
                unloadedTarget.set(target)
                entered.countDown()
                release.await(3, java.util.concurrent.TimeUnit.SECONDS)
                true
            }
            val job = async(Dispatchers.Default) {
                LocalOcrClient.shutdownAndWait(target = "upscale", timeoutMs = 3_000L)
            }
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(job.isCompleted, "shutdownAndWait must not return before native unload finishes")
            release.countDown()
            assertTrue(job.await())
            assertEquals("upscale", unloadedTarget.get())

            // Native unload failure must return false instead of reporting fake success.
            LocalOcrClient.nativeUnloadHookForTest = { false }
            assertFalse(LocalOcrClient.shutdownAndWait(target = "all", timeoutMs = 1_000L))
        } finally {
            release.countDown()
            LocalOcrClient.nativeLoadedHookForTest = null
            LocalOcrClient.nativeUnloadHookForTest = null
        }
    }

    @Test
    fun maintenanceGateBlocksNewNativeInferenceUntilMaintenanceCompletes() = runBlocking {
        val gateEntered = java.util.concurrent.CountDownLatch(1)
        val releaseGate = java.util.concurrent.CountDownLatch(1)
        try {
            LocalOcrClient.nativeLoadedHookForTest = { true }
            LocalOcrClient.nativeUnloadHookForTest = { true }
            val maintJob = async(Dispatchers.Default) {
                LocalOcrClient.withMaintenanceGate(target = "upscale", timeoutMs = 2_000L) { unloaded ->
                    assertTrue(unloaded)
                    gateEntered.countDown()
                    releaseGate.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    "done"
                }
            }
            assertTrue(gateEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(LocalOcrClient.isMaintenanceGateActive())
            assertFalse(
                LocalOcrClient.tryEnterNativeCall(),
                "new native calls must be rejected while maintenance gate is active",
            )
            releaseGate.countDown()
            assertEquals("done", maintJob.await())
            assertFalse(LocalOcrClient.isMaintenanceGateActive())
            assertTrue(LocalOcrClient.tryEnterNativeCall())
            LocalOcrClient.leaveNativeCallForTest()
        } finally {
            releaseGate.countDown()
            LocalOcrClient.nativeLoadedHookForTest = null
            LocalOcrClient.nativeUnloadHookForTest = null
        }
    }

    @Test
    fun gpuCrashSentinelDefersVerificationUntilRealInferencePerScope() {
        val dir = Files.createTempDirectory("gamanga-sentinel-scope-test-").toFile()
        try {
            val sentinel = GpuCrashSentinel(dir)
            assertFalse(sentinel.isCpuSafeMode())

            // Warmup with verifyOnSuccess=false must NOT mark the OCR scope verified.
            val warmArmed = sentinel.beginGpuCall(useGpu = true, scope = "ocr")
            assertTrue(warmArmed)
            sentinel.endGpuCall(armed = warmArmed, usedGpu = true, scope = "ocr", verifyOnSuccess = false)
            assertFalse(sentinel.isScopeVerified("ocr"))

            // Subsequent real OCR call still arms sentinel and verifies OCR scope on success.
            val ocrArmed = sentinel.beginGpuCall(useGpu = true, scope = "ocr")
            assertTrue(ocrArmed)
            sentinel.endGpuCall(armed = ocrArmed, usedGpu = true, scope = "ocr", verifyOnSuccess = true)
            assertTrue(sentinel.isScopeVerified("ocr"))
            assertFalse(sentinel.isScopeVerified("upscale"))

            // Even after a scope has been verified, subsequent GPU calls must remain armed so
            // mid-session WDDM TDR / mixed-workload driver resets still trip CPU safe mode.
            val secondOcrArmed = sentinel.beginGpuCall(useGpu = true, scope = "ocr")
            assertTrue(secondOcrArmed)
            sentinel.endGpuCall(armed = secondOcrArmed, usedGpu = true, scope = "ocr", verifyOnSuccess = true)

            // Upscale scope remains independent and continues arming sentinel on every GPU call.
            val upArmed = sentinel.beginGpuCall(useGpu = true, scope = "upscale")
            assertTrue(upArmed)
            sentinel.endGpuCall(armed = upArmed, usedGpu = true, scope = "upscale", verifyOnSuccess = true)
            assertTrue(sentinel.isScopeVerified("upscale"))

            // Interrupting a verified scope without endGpuCall must trip CPU safe mode on next startup.
            val crashArmed = sentinel.beginGpuCall(useGpu = true, scope = "upscale")
            assertTrue(crashArmed)
            val nextStartup = GpuCrashSentinel(dir)
            assertTrue(nextStartup.isCpuSafeMode())
            assertTrue(nextStartup.wasTrippedOnThisStartup())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun nativeBufferBoundsValidationRejectsOutOfRangeOrMismatchedLengths() {
        val bridge = app.gamanga.desktop.core.translate.LocalOcrNativeBridge
        assertTrue(bridge.validateNativeBufferBounds(outLen = 1024L, outCap = 2048L, expectedBytes = 1024L))
        assertFalse(bridge.validateNativeBufferBounds(outLen = 2049L, outCap = 2048L, expectedBytes = 2049L))
        assertFalse(bridge.validateNativeBufferBounds(outLen = 1024L, outCap = 2048L, expectedBytes = 512L))
        assertFalse(bridge.validateNativeBufferBounds(outLen = -1L, outCap = 2048L, expectedBytes = -1L))
        assertFalse(
            bridge.validateNativeBufferBounds(
                outLen = 1024L,
                outCap = 2048L,
                expectedBytes = 1024L,
                maxBytes = 512L,
            ),
        )
    }

    @Test
    fun decideUpscaleExecutionScalesTilesAndPacingForLowDedicatedVram() {
        val mib = 1024L * 1024L

        // 2021 MB 核显：启用 GPU 但强制缩小 Real-CUGAN 瓦片至 192 并开启 lowVramPacing
        val d2g = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = true,
            availableVramBytes = 1800L * mib,
            dedicatedTotalBytes = 2021L * mib,
        )
        assertTrue(d2g.useGpu)
        assertFalse(d2g.vramFallback)
        assertEquals(192, d2g.tileSize)
        assertTrue(d2g.lowVramPacing)

        // 512 MB UMA：共享内存充裕时保留 GPU 推理并收敛 tile=192、严格串行且禁用后台预取（单页按需）；极低共享预算时安全熔断
        val dUma = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = true,
            availableVramBytes = 4096L * mib,
            dedicatedTotalBytes = 512L * mib,
        )
        assertTrue(dUma.useGpu)
        assertEquals(192, dUma.tileSize)
        assertTrue(dUma.lowVramPacing)
        assertTrue(dUma.serialOnly)
        assertTrue(dUma.disablePrefetch)
        assertFalse(dUma.allowCpuFallback)

        val dUmaLow = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = true,
            availableVramBytes = 400L * mib,
            dedicatedTotalBytes = 512L * mib,
        )
        assertFalse(dUmaLow.useGpu)
        assertTrue(dUmaLow.vramFallback)
        assertTrue(dUmaLow.disablePrefetch)
        assertFalse(dUmaLow.allowCpuFallback)

        // 3072 MB 独显：Real-CUGAN 上限 256 并开启 lowVramPacing
        val d3g = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = true,
            availableVramBytes = 2600L * mib,
            dedicatedTotalBytes = 3072L * mib,
        )
        assertTrue(d3g.useGpu)
        assertEquals(256, d3g.tileSize)
        assertTrue(d3g.lowVramPacing)

        // 12288 MB 独显：维持默认 384 瓦片且关闭 lowVramPacing，重模型禁静默回退 CPU
        val d12g = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = true,
            availableVramBytes = 10000L * mib,
            dedicatedTotalBytes = 12288L * mib,
        )
        assertTrue(d12g.useGpu)
        assertEquals(384, d12g.tileSize)
        assertFalse(d12g.lowVramPacing)
        assertFalse(d12g.allowCpuFallback)
    }

    @Test
    fun integratedGpuCompatibilityAndAdaptiveBudgets() {
        val mib = 1024L * 1024L
        val gib = 1024L * mib

        // 1. D3D12 UMA 硬件真值优先（零显卡厂商/型号名单）+ 无 D3D12 时的纯数值兜底
        assertTrue(
            app.gamanga.desktop.core.Win32FfmInterop.classifyIntegratedUma(
                d3d12Uma = true,
                dedicatedBytes = 16L * gib,
                sharedBytes = 24L * gib,
            ),
        )
        assertTrue(
            app.gamanga.desktop.core.Win32FfmInterop.classifyIntegratedUma(
                d3d12Uma = true,
                dedicatedBytes = 128L * mib,
                sharedBytes = 8L * gib,
            ),
        )
        assertFalse(
            app.gamanga.desktop.core.Win32FfmInterop.classifyIntegratedUma(
                d3d12Uma = false,
                dedicatedBytes = 2048L * mib,
                sharedBytes = 16L * gib,
            ),
        )
        assertFalse(
            app.gamanga.desktop.core.Win32FfmInterop.classifyIntegratedUma(
                d3d12Uma = false,
                dedicatedBytes = 512L * mib,
                sharedBytes = 16L * gib,
            ),
        )
        assertTrue(
            app.gamanga.desktop.core.Win32FfmInterop.classifyIntegratedUma(
                d3d12Uma = null,
                dedicatedBytes = 0L,
                sharedBytes = 16L * gib,
            ),
        )
        assertTrue(
            app.gamanga.desktop.core.Win32FfmInterop.classifyIntegratedUma(
                d3d12Uma = null,
                dedicatedBytes = 2048L * mib,
                sharedBytes = 8L * gib,
            ),
        )
        assertFalse(
            app.gamanga.desktop.core.Win32FfmInterop.classifyIntegratedUma(
                d3d12Uma = null,
                dedicatedBytes = 2048L * mib,
                sharedBytes = 3072L * mib,
            ),
        )
        assertFalse(
            app.gamanga.desktop.core.Win32FfmInterop.classifyIntegratedUma(
                d3d12Uma = null,
                dedicatedBytes = 8L * gib,
                sharedBytes = 16L * gib,
            ),
        )
        // QueryVideoMemoryInfo 失败时 availableBytesOrNull 必须为 null，避免独显误判显存不足
        val memFailInfo = app.gamanga.desktop.core.GpuVramInfo(
            budgetBytes = 0L,
            currentUsageBytes = 0L,
            dedicatedTotalBytes = 8L * gib,
            hasLocalMemoryInfo = false,
        )
        assertNull(memFailInfo.availableBytesOrNull)
        val memZeroInfo = app.gamanga.desktop.core.GpuVramInfo(
            budgetBytes = 100L * mib,
            currentUsageBytes = 100L * mib,
            dedicatedTotalBytes = 8L * gib,
            hasLocalMemoryInfo = true,
        )
        assertEquals(0L, memZeroInfo.availableBytesOrNull)

        // 2. AMD 2GB UMA + 15253MB 共享预算：ArtCNN 保持 512 流畅；Real-CUGAN 严格串行、健康时放行 1 页预取并禁 CPU 死算
        val amdArt = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = false,
            availableVramBytes = 15253L * mib,
            dedicatedTotalBytes = 2021L * mib,
            isUltraLight = true,
            isIntegratedUma = true,
        )
        assertTrue(amdArt.useGpu)
        assertEquals(512, amdArt.tileSize)
        assertFalse(amdArt.lowVramPacing)
        assertFalse(amdArt.serialOnly)
        assertFalse(amdArt.disablePrefetch)
        assertTrue(amdArt.allowCpuFallback)

        val amdHeavy = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = true,
            availableVramBytes = 15253L * mib,
            dedicatedTotalBytes = 2021L * mib,
            isUltraLight = false,
            isIntegratedUma = true,
        )
        assertTrue(amdHeavy.useGpu)
        assertEquals(192, amdHeavy.tileSize)
        assertTrue(amdHeavy.lowVramPacing)
        assertTrue(amdHeavy.serialOnly)
        assertTrue(amdHeavy.disablePrefetch)
        assertFalse(amdHeavy.allowCpuFallback)
        assertNull(amdHeavy.availableVramMb)

        // 3. 共享预算低于 1536 MiB 时核显高精度触发熔断、禁用预取且不回退 CPU
        val amdHeavyLow = LocalOcrClient.decideUpscaleExecution(
            requestedGpu = true,
            requestedTileSize = 0,
            range255 = true,
            availableVramBytes = 1200L * mib,
            dedicatedTotalBytes = 2021L * mib,
            isUltraLight = false,
            isIntegratedUma = true,
        )
        assertFalse(amdHeavyLow.useGpu)
        assertTrue(amdHeavyLow.vramFallback)
        assertTrue(amdHeavyLow.disablePrefetch)
        assertFalse(amdHeavyLow.allowCpuFallback)

        // 3b. 核显高精度预取：非翻译态允许温和 1 页预读，开启本地翻译时立即停用预读防 WDDM 2s TDR；ArtCNN 与独显继续放行
        LocalOcrClient.resetUpscaleVramCooldownForTest()
        try {
            LocalOcrClient.setIntegratedGpuDetectedForTest(true)
            assertFalse(MangaUpscaleService.isPrefetchBlocked(UpscaleModelId.REAL_CUGAN_2X, translateActive = false))
            assertTrue(MangaUpscaleService.isPrefetchBlocked(UpscaleModelId.REAL_CUGAN_2X, translateActive = true))
            assertFalse(MangaUpscaleService.isPrefetchBlocked(UpscaleModelId.ARTCNN_C4F32_2X, translateActive = true))
            LocalOcrClient.setIntegratedGpuDetectedForTest(false)
            assertFalse(MangaUpscaleService.isPrefetchBlocked(UpscaleModelId.REAL_CUGAN_2X, translateActive = true))
        } finally {
            LocalOcrClient.resetUpscaleVramCooldownForTest()
        }

        // 3c. 核显保护提示气泡通知路由验证
        MangaUpscaleService.reportProtectionNotice(
            UpscaleModelId.REAL_CUGAN_2X,
            UpscaleNoticeKind.IGPU_TRANSLATE_MUTEX,
        )
        val mutexNotice = MangaUpscaleService.vramFallbackNotice.value
        assertNotNull(mutexNotice)
        assertEquals(UpscaleModelId.REAL_CUGAN_2X, mutexNotice.model)
        assertEquals(UpscaleNoticeKind.IGPU_TRANSLATE_MUTEX, mutexNotice.kind)
        assertFalse(mutexNotice.isGpuThrottled)

        // 4. 全性能设备自适应内存池与渲染后端三态及软渲染旁路抗摩尔纹
        assertEquals(96L * mib, MangaUpscaleService.computeAdaptiveUpscaleCacheBytes(8L * gib))
        assertEquals(144L * mib, MangaUpscaleService.computeAdaptiveUpscaleCacheBytes(16L * gib))
        assertEquals(192L * mib, MangaUpscaleService.computeAdaptiveUpscaleCacheBytes(32L * gib))

        val lowCfg = ImageCache.computeAdaptivePagePoolConfig(8L * gib, 4)
        assertEquals(144L * mib, lowCfg.pageBudgetBytes)
        assertEquals(2, lowCfg.foregroundPermits)
        assertEquals(1, lowCfg.prefetchPermits)
        val midCfg = ImageCache.computeAdaptivePagePoolConfig(15800L * mib, 12)
        assertEquals(224L * mib, midCfg.pageBudgetBytes)
        assertEquals(4, midCfg.foregroundPermits)
        assertEquals(1, midCfg.prefetchPermits)
        val highCfg = ImageCache.computeAdaptivePagePoolConfig(32L * gib, 16)
        assertEquals(320L * mib, highCfg.pageBudgetBytes)
        assertEquals(5, highCfg.foregroundPermits)
        assertEquals(3, highCfg.prefetchPermits)

        assertNull(app.gamanga.desktop.core.RenderBackend.renderApiPropertyForPref(null))
        assertNull(app.gamanga.desktop.core.RenderBackend.renderApiPropertyForPref("1"))
        assertEquals("OPENGL", app.gamanga.desktop.core.RenderBackend.renderApiPropertyForPref("opengl"))
        assertEquals("SOFTWARE_FAST", app.gamanga.desktop.core.RenderBackend.renderApiPropertyForPref("0"))
        assertEquals("SOFTWARE_FAST", app.gamanga.desktop.core.RenderBackend.renderApiPropertyForPref("software"))

        assertFalse(
            app.gamanga.desktop.ui.reader.shouldApplyAntiMoire(
                enabled = true,
                upscaleActive = false,
                renderScale = 0.5f,
                forceWithUpscale = false,
                softwareRender = true,
            ),
        )
        assertTrue(
            app.gamanga.desktop.ui.reader.shouldApplyAntiMoire(
                enabled = true,
                upscaleActive = false,
                renderScale = 0.5f,
                forceWithUpscale = false,
                softwareRender = false,
            ),
        )
    }

    @Test
    fun highPrecisionUpscaleRequiresGpuAndVulkanRunnerGuardsBlackwellAndCircuitBreaker() {
        assertTrue(UpscaleModelId.REAL_CUGAN_2X.requiresGpu)
        assertFalse(UpscaleModelId.ARTCNN_C4F32_2X.requiresGpu)

        assertTrue(
            MangaUpscalePluginManager.isHighPrecisionGpuAvailable(
                gpuAcceleration = true,
                cpuSafeMode = false,
                hasHardwareGpu = true,
            ),
        )
        assertFalse(
            MangaUpscalePluginManager.isHighPrecisionGpuAvailable(
                gpuAcceleration = false,
                cpuSafeMode = false,
                hasHardwareGpu = true,
            ),
        )
        assertFalse(
            MangaUpscalePluginManager.isHighPrecisionGpuAvailable(
                gpuAcceleration = true,
                cpuSafeMode = true,
                hasHardwareGpu = true,
            ),
        )
        assertFalse(
            MangaUpscalePluginManager.isHighPrecisionGpuAvailable(
                gpuAcceleration = true,
                cpuSafeMode = false,
                hasHardwareGpu = false,
            ),
        )

        assertTrue(RealCuganVulkanRunner.isAdapterVulkanEligible(isIntegratedUma = false))
        assertFalse(RealCuganVulkanRunner.isAdapterVulkanEligible(isIntegratedUma = true))

        // 验证 models-pro [0.15, 0.85] 正/反 LUT 映射与 Alpha 通道保留
        assertEquals(38, RealCuganVulkanRunner.PRO_FORWARD_LUT[0].toInt() and 0xFF)
        assertEquals(217, RealCuganVulkanRunner.PRO_FORWARD_LUT[255].toInt() and 0xFF)
        assertEquals(0, RealCuganVulkanRunner.PRO_INVERSE_LUT[38].toInt() and 0xFF)
        assertEquals(255, RealCuganVulkanRunner.PRO_INVERSE_LUT[217].toInt() and 0xFF)
        val sample = byteArrayOf(0, 128.toByte(), 255.toByte(), 200.toByte())
        RealCuganVulkanRunner.remapRgbaBytesInPlace(sample, RealCuganVulkanRunner.PRO_FORWARD_LUT)
        assertEquals(38, sample[0].toInt() and 0xFF)
        assertEquals(217, sample[2].toInt() and 0xFF)
        assertEquals(200, sample[3].toInt() and 0xFF, "Alpha 通道不得被动态范围映射修改")
        RealCuganVulkanRunner.remapRgbaBytesInPlace(sample, RealCuganVulkanRunner.PRO_INVERSE_LUT)
        assertEquals(0, sample[0].toInt() and 0xFF)
        assertEquals(255, sample[2].toInt() and 0xFF)
        assertEquals(200, sample[3].toInt() and 0xFF)

        assertEquals(200, RealCuganVulkanRunner.resolveTileSize(isIntegratedUma = true))
        assertEquals(0, RealCuganVulkanRunner.resolveTileSize(isIntegratedUma = false))

        RealCuganVulkanRunner.resetCircuitBreakerForTest()
        assertFalse(RealCuganVulkanRunner.isCircuitBroken())
        RealCuganVulkanRunner.tripCircuitBreaker("test failure")
        assertTrue(RealCuganVulkanRunner.isCircuitBroken())
        assertFalse(RealCuganVulkanRunner.isAdapterVulkanEligible(isIntegratedUma = false))
        assertFalse(MangaUpscalePluginManager.shouldDownloadVulkanForHighPrecision(isIntegratedUma = false))
        RealCuganVulkanRunner.resetCircuitBreakerForTest()
        assertFalse(RealCuganVulkanRunner.isCircuitBroken())
        val expectedWhenNoRuntime = !MangaUpscalePluginManager.isRuntimeReady()
        assertEquals(
            expectedWhenNoRuntime,
            MangaUpscalePluginManager.shouldDownloadVulkanForHighPrecision(isIntegratedUma = false),
        )
        assertFalse(MangaUpscalePluginManager.shouldDownloadVulkanForHighPrecision(isIntegratedUma = true))
        assertTrue(MangaUpscalePluginCatalog.isVulkanBundleAutoDownloadable())
        assertEquals(5, MangaUpscalePluginCatalog.realCuganVulkanBundle.entryWhitelist.size)
    }

    @Test
    fun adaptivePrefetchAndIsolatedWorkerSafeModeTripWorkWithoutModelLists() {
        val fastGpu = MangaUpscaleService.UpscalePerfTelemetry(emaElapsedMs = 350L, lastUsedGpu = true, sampleCount = 3)
        val fastIgpu = MangaUpscaleService.UpscalePerfTelemetry(emaElapsedMs = 1900L, lastUsedGpu = true, sampleCount = 2)
        val slowIgpu = MangaUpscaleService.UpscalePerfTelemetry(emaElapsedMs = 4900L, lastUsedGpu = true, sampleCount = 2)
        val slowCpu = MangaUpscaleService.UpscalePerfTelemetry(emaElapsedMs = 2400L, lastUsedGpu = false, sampleCount = 2)
        val coldIgpu = MangaUpscaleService.UpscalePerfTelemetry(emaElapsedMs = 4200L, lastUsedGpu = true, sampleCount = 1)

        // 核显高精度：首帧未测前先 0 预读；首帧 <=8s 放行 1 页；热态 <=4500ms 1 页；弱核显 >4500ms 0 预读；开翻译强制 0 预读
        assertEquals(
            0,
            MangaUpscaleService.resolveAdaptivePrefetchLookahead(
                UpscaleModelId.REAL_CUGAN_2X, isDoublePage = false, isIntegratedUma = true,
                translateActive = false, activeOcrWaiters = 0, vramConstrained = false,
                lowVramPacing = true, gpuSafeMode = false, telemetry = null,
            ),
        )
        assertEquals(
            1,
            MangaUpscaleService.resolveAdaptivePrefetchLookahead(
                UpscaleModelId.REAL_CUGAN_2X, isDoublePage = false, isIntegratedUma = true,
                translateActive = false, activeOcrWaiters = 0, vramConstrained = false,
                lowVramPacing = true, gpuSafeMode = false, telemetry = coldIgpu,
            ),
        )
        assertEquals(
            1,
            MangaUpscaleService.resolveAdaptivePrefetchLookahead(
                UpscaleModelId.REAL_CUGAN_2X, isDoublePage = false, isIntegratedUma = true,
                translateActive = false, activeOcrWaiters = 0, vramConstrained = false,
                lowVramPacing = true, gpuSafeMode = false, telemetry = fastIgpu,
            ),
        )
        assertEquals(
            0,
            MangaUpscaleService.resolveAdaptivePrefetchLookahead(
                UpscaleModelId.REAL_CUGAN_2X, isDoublePage = false, isIntegratedUma = true,
                translateActive = false, activeOcrWaiters = 0, vramConstrained = false,
                lowVramPacing = true, gpuSafeMode = false, telemetry = slowIgpu,
            ),
        )
        assertEquals(
            0,
            MangaUpscaleService.resolveAdaptivePrefetchLookahead(
                UpscaleModelId.REAL_CUGAN_2X, isDoublePage = false, isIntegratedUma = true,
                translateActive = true, activeOcrWaiters = 0, vramConstrained = false,
                lowVramPacing = true, gpuSafeMode = false, telemetry = fastIgpu,
            ),
        )
        // 冷启动单样本（sampleCount=1）不应直接把流畅独显/轻量模型永久打成 0 预读
        val coldSample = MangaUpscaleService.UpscalePerfTelemetry(emaElapsedMs = 3200L, lastUsedGpu = true, sampleCount = 1)
        assertEquals(
            2,
            MangaUpscaleService.resolveAdaptivePrefetchLookahead(
                UpscaleModelId.REAL_CUGAN_2X, isDoublePage = false, isIntegratedUma = false,
                translateActive = false, activeOcrWaiters = 0, vramConstrained = false,
                lowVramPacing = false, gpuSafeMode = false, telemetry = coldSample,
            ),
        )
        // 验证 resetPerfTelemetryForTest + recordUpscalePerformance
        MangaUpscaleService.resetPerfTelemetryForTest()
        MangaUpscaleService.recordUpscalePerformance(UpscaleModelId.ARTCNN_C4F32_2X, elapsedMs = 200L, usedGpu = true)
        MangaUpscaleService.recordUpscalePerformance(UpscaleModelId.ARTCNN_C4F32_2X, elapsedMs = 400L, usedGpu = true)
        // 连续 2 次独立子进程 GPU 崩溃才触发安全模式
        val sentinel = app.gamanga.desktop.core.translate.LocalOcrNativeBridge.gpuSentinel
        val hadSafeMode = sentinel.isCpuSafeMode()
        try {
            sentinel.resetSafeMode()
            assertFalse(LocalOcrClient.recordWorkerGpuCrashForTest())
            assertEquals(1, LocalOcrClient.consecutiveWorkerGpuCrashesForTest())
            assertTrue(LocalOcrClient.recordWorkerGpuCrashForTest())
            assertTrue(sentinel.isCpuSafeMode())
        } finally {
            if (!hadSafeMode) sentinel.resetSafeMode()
            MangaUpscaleService.resetPerfTelemetryForTest()
        }
        // 充裕流畅独显：单页 2、双页 4；CPU 慢跑 0；安全模式/限流 0
        assertEquals(
            2,
            MangaUpscaleService.resolveAdaptivePrefetchLookahead(
                UpscaleModelId.REAL_CUGAN_2X, isDoublePage = false, isIntegratedUma = false,
                translateActive = false, activeOcrWaiters = 0, vramConstrained = false,
                lowVramPacing = false, gpuSafeMode = false, telemetry = fastGpu,
            ),
        )
        assertEquals(
            4,
            MangaUpscaleService.resolveAdaptivePrefetchLookahead(
                UpscaleModelId.REAL_CUGAN_2X, isDoublePage = true, isIntegratedUma = false,
                translateActive = false, activeOcrWaiters = 0, vramConstrained = false,
                lowVramPacing = false, gpuSafeMode = false, telemetry = fastGpu,
            ),
        )
        assertEquals(
            0,
            MangaUpscaleService.resolveAdaptivePrefetchLookahead(
                UpscaleModelId.ARTCNN_C4F32_2X, isDoublePage = false, isIntegratedUma = true,
                translateActive = false, activeOcrWaiters = 0, vramConstrained = false,
                lowVramPacing = false, gpuSafeMode = true, telemetry = slowCpu,
            ),
        )
        assertEquals(
            1,
            MangaUpscaleService.resolveAdaptivePrefetchLookahead(
                UpscaleModelId.ARTCNN_C4F32_2X, isDoublePage = false, isIntegratedUma = true,
                translateActive = false, activeOcrWaiters = 0, vramConstrained = false,
                lowVramPacing = false, gpuSafeMode = false, telemetry = fastIgpu,
            ),
        )

        // 独立子进程连续 GPU 崩溃 2 次自动触发 CPU 安全模式
        val sentinelDir = Files.createTempDirectory("gamanga-worker-sentinel").toFile()
        try {
            val sentinel = app.gamanga.desktop.core.translate.GpuCrashSentinel(sentinelDir)
            assertFalse(sentinel.isCpuSafeMode())
            sentinel.tripSafeMode("test_repeated_crash")
            assertTrue(sentinel.isCpuSafeMode())
            assertTrue(File(sentinelDir, "gpu_safe_mode.flag").isFile)
            sentinel.resetSafeMode()
            assertFalse(sentinel.isCpuSafeMode())
            assertFalse(File(sentinelDir, "gpu_safe_mode.flag").exists())
        } finally {
            sentinelDir.deleteRecursively()
        }
    }

    @Test
    fun extractRealCuganVulkanZipEnforcesWhitelistAndRejectsMissingFiles() {
        val tmpDir = Files.createTempDirectory("gamanga-vulkan-zip-test").toFile()
        try {
            val zipFile = File(tmpDir, "bundle.zip")
            val whitelist = MangaUpscalePluginCatalog.realCuganVulkanBundle.entryWhitelist
            java.util.zip.ZipOutputStream(java.io.FileOutputStream(zipFile)).use { zos ->
                whitelist.keys.forEach { entryName ->
                    zos.putNextEntry(java.util.zip.ZipEntry(entryName))
                    zos.write("payload-$entryName".toByteArray())
                    zos.closeEntry()
                }
                // 恶意路径与非白名单文件必须被忽略
                zos.putNextEntry(java.util.zip.ZipEntry("../evil.txt"))
                zos.write("evil".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(java.util.zip.ZipEntry("realcugan-ncnn-vulkan-20220728-windows/README.md"))
                zos.write("ignored".toByteArray())
                zos.closeEntry()
            }
            val stagingDir = File(tmpDir, "staging")
            MangaUpscalePluginManager.extractRealCuganVulkanZip(zipFile, stagingDir, whitelist)
            whitelist.values.forEach { rel ->
                assertTrue(File(stagingDir, rel).isFile, "missing extracted $rel")
            }
            assertFalse(File(tmpDir, "evil.txt").exists())
            assertFalse(File(stagingDir, "README.md").exists())
            assertTrue(RealCuganVulkanRunner.isInstalled(tmpDir.apply {
                val bundle = RealCuganVulkanRunner.bundleDir(this)
                stagingDir.renameTo(bundle)
            }))

            // 缺少必需条目时必须抛错
            val brokenZip = File(tmpDir, "broken.zip")
            java.util.zip.ZipOutputStream(java.io.FileOutputStream(brokenZip)).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry(whitelist.keys.first()))
                zos.write("only-one".toByteArray())
                zos.closeEntry()
            }
            assertFailsWith<IllegalStateException> {
                MangaUpscalePluginManager.extractRealCuganVulkanZip(brokenZip, File(tmpDir, "staging2"), whitelist)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun detectUpscaleArtifactCorruptionCatchesMagentaCheckerboardAndAllowsCleanPages() {
        fun makePayload(pixelAt: (x: Int, y: Int) -> Triple<Int, Int, Int>): app.gamanga.desktop.ui.PageBitmapPayload {
            val w = 64
            val h = 64
            val bmp = org.jetbrains.skia.Bitmap().apply {
                allocPixels(org.jetbrains.skia.ImageInfo(w, h, org.jetbrains.skia.ColorType.BGRA_8888, org.jetbrains.skia.ColorAlphaType.PREMUL))
            }
            val bytes = ByteArray(w * h * 4)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val (r, g, b) = pixelAt(x, y)
                    val idx = (y * w + x) * 4
                    bytes[idx] = b.toByte()
                    bytes[idx + 1] = g.toByte()
                    bytes[idx + 2] = r.toByte()
                    bytes[idx + 3] = 255.toByte()
                }
            }
            bmp.installPixels(bytes)
            val img = org.jetbrains.skia.Image.makeFromBitmap(bmp).use { it.toComposeImageBitmap() }
            bmp.close()
            return app.gamanga.desktop.ui.PageBitmapPayload(tiles = listOf(img))
        }

        val cleanBw = makePayload { x, _ -> val v = if (x < 32) 20 else 240; Triple(v, v, v) }
        assertFalse(RealCuganVulkanRunner.detectUpscaleArtifactCorruption(inputMonochrome = true, output = cleanBw))
        assertFalse(RealCuganVulkanRunner.detectUpscaleArtifactCorruption(inputMonochrome = false, output = cleanBw))

        val corruptedBw = makePayload { x, y ->
            if ((x + y) % 2 == 0) Triple(255, 0, 255) else Triple(0, 255, 60)
        }
        assertTrue(RealCuganVulkanRunner.detectUpscaleArtifactCorruption(inputMonochrome = true, output = corruptedBw))
        assertTrue(RealCuganVulkanRunner.detectUpscaleArtifactCorruption(inputMonochrome = false, output = corruptedBw))
        assertTrue(RealCuganVulkanRunner.detectUpscaleArtifactCorruption(inputMonochrome = null, output = corruptedBw))

        // 局部温和彩色的黑白页（如彩色印章/水印）不得误报花屏并熔断 Vulkan
        val mildColorAccent = makePayload { x, _ ->
            if (x < 24) Triple(160, 120, 100) else Triple(230, 230, 230)
        }
        assertFalse(RealCuganVulkanRunner.detectUpscaleArtifactCorruption(inputMonochrome = true, output = mildColorAccent))

        // 高分原片同样支持预降采样后再 2× AI 锐化重建（不再一刀切跳过）
        val downscaled = MangaUpscaleService.computeForceDownscaleTarget(3200, 4800)
        assertNotNull(downscaled)
        assertTrue(maxOf(downscaled.first, downscaled.second) <= 1920)
        val winShm = app.gamanga.desktop.core.Win32FfmInterop.createSharedMemory(
            "Local\\gamanga_ai_test_${ProcessHandle.current().pid()}_1",
            1024L,
        )
        if (app.gamanga.desktop.core.Win32FfmInterop.isWindows()) {
            assertNotNull(winShm)
            winShm.use { shm ->
                val payload = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
                shm.writeBytes(payload)
                assertTrue(shm.readBytes(payload.size).contentEquals(payload))
            }
            assertNull(app.gamanga.desktop.core.Win32FfmInterop.createSharedMemory("Global\\bad_prefix", 1024L))
        }
    }

    @Test
    fun highPrecisionInstalledStateMatchesVulkanEligibilityOnUmaVsDiscrete() {
        val tempDir = kotlin.io.path.createTempDirectory("gamanga-upscale-vk-test").toFile()
        val mDir = RealCuganVulkanRunner.modelDir(tempDir)
        val exeFile = RealCuganVulkanRunner.executableFile(tempDir)
        val paramFile = File(mDir, "up2x-conservative.param")
        val binFile = File(mDir, "up2x-conservative.bin")
        try {
            mDir.mkdirs()
            exeFile.writeBytes(byteArrayOf(1))
            paramFile.writeBytes(byteArrayOf(1))
            binFile.writeBytes(byteArrayOf(1))
            RealCuganVulkanRunner.resetCircuitBreakerForTest()

            assertFalse(
                MangaUpscalePluginManager.isModelInstalled(UpscaleModelId.REAL_CUGAN_2X, isIntegratedUma = true, upscaleDir = tempDir),
                "核显仅残留 Vulkan 套件且无 ONNX 时不得显示为已安装",
            )
            assertTrue(
                MangaUpscalePluginManager.isModelInstalled(UpscaleModelId.REAL_CUGAN_2X, isIntegratedUma = false, upscaleDir = tempDir),
                "独显存在完整 Vulkan 套件时应识别为已安装",
            )
            assertFalse(
                MangaUpscalePluginManager.isModelReady(UpscaleModelId.REAL_CUGAN_2X, isIntegratedUma = true, upscaleDir = tempDir),
            )
            assertTrue(
                MangaUpscalePluginManager.isModelReady(UpscaleModelId.REAL_CUGAN_2X, isIntegratedUma = false, upscaleDir = tempDir),
            )
        } finally {
            runCatching { tempDir.deleteRecursively() }
        }
    }
}
