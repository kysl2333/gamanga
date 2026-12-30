package app.gamanga.desktop.core.translate

import androidx.compose.ui.graphics.asComposeImageBitmap
import app.gamanga.desktop.model.CropRect
import app.gamanga.desktop.model.ReaderMode
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TranslateSpeedAndPriorityTest {

    @Test
    fun freeModeCancelsOffscreenPrefetchImmediatelyAndPromotesVisiblePrefetch() {
        val plan = ReaderTranslateScheduler.planPageChangeActions(
            activeJobs = mapOf(
                2 to true,  // 旧预译但不在当前可见页，必须立刻取消腾通道
                4 to true,  // 刚好翻到的当前页，正在预译中 -> 无损晋升不取消
                6 to true,  // 更远预译 -> 取消
            ),
            visiblePages = listOf(4),
            translatedPages = emptySet(),
            isFreeMode = true,
            isDoubleMode = false,
            prefetchNext = true,
        )
        assertEquals(listOf(4), plan.promotePages)
        assertEquals(listOf(2, 6), plan.cancelPages)
    }

    @Test
    fun paidModeKeepsNearbyPrefetchButPrunesFarOutsideWindowAndPromotesVisible() {
        val plan = ReaderTranslateScheduler.planPageChangeActions(
            activeJobs = mapOf(
                0 to true,  // 滑出窗口 -> 取消
                3 to true,  // 进入可见页 -> 晋升
                4 to true,  // 窗口内最近预译 -> 保留
                5 to true,  // 窗口内次近预译 -> 保留
                6 to true,  // 窗口内但超过 2 个且可见页未就绪 -> 取消最远
                10 to true, // 远超窗口 -> 取消
            ),
            visiblePages = listOf(3),
            translatedPages = emptySet(),
            isFreeMode = false,
            isDoubleMode = false,
            prefetchNext = true,
        )
        assertEquals(listOf(3), plan.promotePages)
        assertEquals(listOf(0, 6, 10), plan.cancelPages)
    }

    @Test
    fun turnPageDebounceIsTightenedPerMode() {
        assertEquals(140L, ReaderTranslateScheduler.computeTurnPageDebounceMs(ReaderMode.SINGLE, hasNeedCurrent = true))
        assertEquals(140L, ReaderTranslateScheduler.computeTurnPageDebounceMs(ReaderMode.DOUBLE, hasNeedCurrent = true))
        assertEquals(200L, ReaderTranslateScheduler.computeTurnPageDebounceMs(ReaderMode.VERTICAL, hasNeedCurrent = true))
        assertEquals(180L, ReaderTranslateScheduler.computeTurnPageDebounceMs(ReaderMode.SINGLE, hasNeedCurrent = false))
    }

    @Test
    fun encodeBitmapToGrgbBytesWritesValidHeaderAndDimensions() {
        val skia = Bitmap()
        skia.allocN32Pixels(8, 6)
        skia.erase(0xFF112233.toInt())
        val img = skia.asComposeImageBitmap()

        val full = AiTranslateClient.encodeBitmapToGrgbBytes(img)
        assertEquals(16 + 8 * 6 * 4, full.size)
        assertEquals("GRGB", String(full, 0, 4, Charsets.US_ASCII))
        val fullBuf = ByteBuffer.wrap(full).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(8, fullBuf.getInt(4))
        assertEquals(6, fullBuf.getInt(8))
        assertEquals(1, fullBuf.getInt(12))

        val cropped = AiTranslateClient.encodeBitmapToGrgbBytes(img, CropRect(0.25f, 0f, 0.75f, 0.5f))
        assertEquals("GRGB", String(cropped, 0, 4, Charsets.US_ASCII))
        val cropBuf = ByteBuffer.wrap(cropped).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(4, cropBuf.getInt(4))
        assertEquals(3, cropBuf.getInt(8))
        assertEquals(1, cropBuf.getInt(12))
        assertEquals(16 + 4 * 3 * 4, cropped.size)
    }

    @Test
    fun incrementalOcrParserExtractsOnlyClosedEntriesAndHandlesEscapesAndThinkTags() {
        val flatStream = "<think>思考中</think>```json\n{\"1\":\"你好，\\\"世界\\\"！\",\"2\":\"马上\n来\",\"3\":\"尚未闭"
        val flatMap = AiTranslateClient.extractIncrementalOcrMap(flatStream)
        assertEquals(2, flatMap.size)
        assertEquals("你好，\"世界\"！", flatMap[1])
        assertEquals("马上\n来", flatMap[2])
        assertFalse(flatMap.containsKey(3))

        val structStream = """{"items":[{"index":1,"translated":"第一句"},{"index":2,"translated":"第二句"},{"index":3,"translated":"没完"""
        val structMap = AiTranslateClient.extractIncrementalOcrMap(structStream)
        assertEquals(mapOf(1 to "第一句", 2 to "第二句"), structMap)
    }

    @Test
    fun incrementalVisionParserExtractsOnlyClosedItemsAndFiltersSfx() {
        val stream = """{"items":[
            {"index":1,"kind":"dialogue","original":"おい","translated":"喂","box_2d":[100,200,300,400]},
            {"index":2,"kind":"sfx","original":"ドン","translated":"咚","box_2d":[400,200,500,350]},
            {"index":3,"kind":"narration","original":"つづく","translated":"未完"""
        val items = AiTranslateClient.extractIncrementalVisionItems(stream)
        assertEquals(1, items.size)
        assertEquals("喂", items[0].translated)
        assertEquals(0.2f, items[0].box!!.left, 0.001f)
    }

    @Test
    fun partialResultFlagDefaultsFalseAndDistinguishesInFlightStream() {
        val finalRes = AiTranslateResult(emptyList(), "", elapsedMs = 10L, model = "m")
        val partialRes = finalRes.copy(isPartial = true)
        assertFalse(finalRes.isPartial)
        assertTrue(partialRes.isPartial)
    }

    @Test
    fun bilibiliOcrTokenBudgetAndFallbackRulesMatchEndpointLimits() {
        val shortRegions = listOf(
            LocalOcrDetectedRegion(1, "dialogue", TextBoxRect(0f, 0f, 0.2f, 0.2f), "やあ"),
        )
        assertEquals(1024, AiTranslateClient.resolveBilibiliOcrMaxTokens(shortRegions))

        val longRegions = listOf(
            LocalOcrDetectedRegion(1, "dialogue", TextBoxRect(0f, 0f, 0.5f, 0.5f), "あ".repeat(2000)),
        )
        assertEquals(AiTranslateClient.BILIBILI_MAX_OUTPUT_TOKENS, AiTranslateClient.resolveBilibiliOcrMaxTokens(longRegions))

        assertEquals(
            AiProviderPreset.BILIBILI_ULTRA_FAST_MODEL,
            AiTranslateClient.resolveBilibiliFallbackModel("Index-Translate-9B", allowTextOnlyFallback = true),
        )
        assertEquals(
            AiProviderPreset.BILIBILI_ULTRA_FAST_MODEL,
            AiTranslateClient.resolveBilibiliFallbackModel("Index-Translate-35B-A3B", allowTextOnlyFallback = true),
        )
        assertEquals(
            null,
            AiTranslateClient.resolveBilibiliFallbackModel("Index-Translate-2B", allowTextOnlyFallback = true),
        )
        assertEquals(
            null,
            AiTranslateClient.resolveBilibiliFallbackModel("Index-Translate-9B", allowTextOnlyFallback = false),
        )

        assertTrue(AiTranslateClient.isRetryableGatewayStatus(502))
        assertTrue(AiTranslateClient.isRetryableGatewayStatus(503))
        assertTrue(AiTranslateClient.isRetryableGatewayStatus(504))
        assertFalse(AiTranslateClient.isRetryableGatewayStatus(400))
        assertFalse(AiTranslateClient.isRetryableGatewayStatus(500))
    }

    @Test
    fun freeModeCancelsOffscreenOldForegroundPageWhenVisiblePagePendingAndKeepsPrefetchWhenReady() {
        val cancelOldFg = ReaderTranslateScheduler.planPageChangeActions(
            activeJobs = mapOf(
                0 to false, // 刚翻过去的旧前台页
                1 to true,  // 当前可见页，正在预译中 -> 无损晋升
            ),
            visiblePages = listOf(1),
            translatedPages = emptySet(),
            isFreeMode = true,
            isDoubleMode = false,
            prefetchNext = true,
        )
        assertEquals(listOf(1), cancelOldFg.promotePages)
        assertEquals(listOf(0), cancelOldFg.cancelPages)

        val keepWindowPrefetch = ReaderTranslateScheduler.planPageChangeActions(
            activeJobs = mapOf(
                2 to true,
                3 to true,
                9 to true,
            ),
            visiblePages = listOf(1),
            translatedPages = setOf(1),
            isFreeMode = true,
            isDoubleMode = false,
            prefetchNext = true,
        )
        assertEquals(emptyList(), keepWindowPrefetch.promotePages)
        assertEquals(listOf(9), keepWindowPrefetch.cancelPages)
    }

    @Test
    fun bilibili9bFallsBackTo2bOn504AndSseFirstByteTimeoutThenUsesCooldown() = runBlocking {
        val seenModels = Collections.synchronizedList(ArrayList<String>())
        val mode = AtomicInteger(0) // 0=504, 1=200 SSE stall, 2=direct cooldown
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            val reqText = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val modelMatch = Regex("\"model\"\\s*:\\s*\"([^\"]+)\"").find(reqText)?.groupValues?.get(1).orEmpty()
            seenModels.add(modelMatch)
            if (modelMatch.contains("9B", ignoreCase = true)) {
                if (mode.get() == 0) {
                    val err = """{"error":{"message":"gateway timeout"}}""".toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(504, err.size.toLong())
                    ex.responseBody.use { it.write(err) }
                    return@createContext
                }
                if (mode.get() == 1) {
                    ex.responseHeaders.add("Content-Type", "text/event-stream")
                    ex.sendResponseHeaders(200, 0)
                    runCatching {
                        Thread.sleep(2_000L)
                        ex.responseBody.close()
                    }
                    return@createContext
                }
            }
            val sse = buildString {
                append("data: {\"choices\":[{\"delta\":{\"content\":\"{\\\"1\\\":\\\"")
                append("你好")
                append("\\\"}\"},\"finish_reason\":\"stop\"}]}\n\n")
                append("data: [DONE]\n\n")
            }.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, sse.size.toLong())
            ex.responseBody.use { it.write(sse) }
        }
        server.start()
        val baseUrl = "http://127.0.0.1:${server.address.port}/v1"
        val regions = listOf(LocalOcrDetectedRegion(1, "dialogue", TextBoxRect(0.1f, 0.1f, 0.3f, 0.3f), "こんにちは"))
        val settings = AiTranslateSettings(
            enabled = true,
            provider = AiProviderPreset.BILIBILI_INDEX_TRANSLATE,
            baseUrl = baseUrl,
            model = AiProviderPreset.BILIBILI_FAST_TEXT_MODEL,
        )
        try {
            AiTranslateClient.resetBilibili9bCooldownForTest()
            AiTranslateClient.bilibili9bFirstByteTimeoutMsForTest = 600L

            // 1) 9B 返回 504 -> 立刻回退 2B 成功并标记 usedFallbackModel=true
            mode.set(0)
            val r504 = AiTranslateClient.translateOcrRegionsStream(settings, regions, readingOrderRtl = true).getOrThrow()
            assertTrue(r504.usedFallbackModel)
            assertEquals("你好", r504.items.single().translated)
            assertEquals(listOf("Index-Translate-9B", "Index-Translate-2B"), seenModels.toList())

            // 2) 冷却期内再次请求 9B -> 直接路由 2B，不重复等待 9B
            seenModels.clear()
            mode.set(2)
            val rCooldown = AiTranslateClient.translateOcrRegionsStream(settings, regions, readingOrderRtl = true).getOrThrow()
            assertTrue(rCooldown.usedFallbackModel)
            assertEquals(listOf("Index-Translate-2B"), seenModels.toList())

            // 3) 清冷却后模拟 9B 返回 200 SSE 响应头但首包挂死 -> 600ms 超时后回退 2B 成功
            AiTranslateClient.resetBilibili9bCooldownForTest()
            AiTranslateClient.bilibili9bFirstByteTimeoutMsForTest = 600L
            seenModels.clear()
            mode.set(1)
            val rStall = AiTranslateClient.translateOcrRegionsStream(settings, regions, readingOrderRtl = true).getOrThrow()
            assertTrue(rStall.usedFallbackModel)
            assertEquals("你好", rStall.items.single().translated)
            assertEquals(listOf("Index-Translate-9B", "Index-Translate-2B"), seenModels.toList())
        } finally {
            AiTranslateClient.resetBilibili9bCooldownForTest()
            server.stop(0)
        }
    }

    @Test
    fun freeModeKeepsForegroundWaiterCountUntilStreamCompletesSoPrefetchCannotCutIn() = runBlocking {
        val fgStarted = CompletableDeferred<Unit>()
        val releaseFg = CompletableDeferred<Unit>()
        val callOrder = Collections.synchronizedList(ArrayList<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            val reqText = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val tag = if (reqText.contains("FG1")) "FG1" else if (reqText.contains("FG2")) "FG2" else "BG"
            callOrder.add(tag)
            if (tag == "FG1") {
                fgStarted.complete(Unit)
                runBlocking { releaseFg.await() }
            }
            val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"{\\\"1\\\":\\\"$tag\\\"}\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                .toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, sse.size.toLong())
            ex.responseBody.use { it.write(sse) }
        }
        server.start()
        val settings = AiTranslateSettings(
            enabled = true,
            provider = AiProviderPreset.BILIBILI_INDEX_TRANSLATE,
            baseUrl = "http://127.0.0.1:${server.address.port}/v1",
            model = AiProviderPreset.BILIBILI_ULTRA_FAST_MODEL,
        )
        try {
            val fg1 = async {
                AiTranslateClient.translateOcrRegionsStream(
                    settings,
                    listOf(LocalOcrDetectedRegion(1, "dialogue", TextBoxRect(0f, 0f, 0.2f, 0.2f), "FG1")),
                    readingOrderRtl = true,
                    isPrefetch = false,
                )
            }
            fgStarted.await()
            assertTrue(AiTranslateClient.activeFreeForegroundWaitersForTest() >= 1, "FG1 执行期间前台计数必须保持 > 0")

            val bg = async {
                AiTranslateClient.translateOcrRegionsStream(
                    settings,
                    listOf(LocalOcrDetectedRegion(1, "dialogue", TextBoxRect(0f, 0f, 0.2f, 0.2f), "BG")),
                    readingOrderRtl = true,
                    isPrefetch = true,
                )
            }
            delay(80L)
            val fg2 = async {
                AiTranslateClient.translateOcrRegionsStream(
                    settings,
                    listOf(LocalOcrDetectedRegion(1, "dialogue", TextBoxRect(0f, 0f, 0.2f, 0.2f), "FG2")),
                    readingOrderRtl = true,
                    isPrefetch = false,
                )
            }
            delay(80L)
            releaseFg.complete(Unit)
            fg1.await()
            fg2.await()
            bg.await()
            assertEquals(listOf("FG1", "FG2", "BG"), callOrder.toList())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun tolerantFlatJsonParserRecoversMissingAsciiQuotesLikeJapaneseCornerBrackets() {
        val malformed = """{"1":「...だとしても...」,"2":「なんで学校に来ないなんてことするの！？」,"3":"全部あんたのせいなんだから！！","4":「病気になるくらいいじめるのもよくないでしょ...","5":"ま...とにかく","6":"この件、あんたの両親としっかり話し合わないと...","7":"！？","8":"注：脱ぐ"}"""
        val regions = (1..8).map { idx ->
            LocalOcrDetectedRegion(idx, "dialogue", TextBoxRect(0.1f, 0.1f, 0.3f, 0.3f), "原文$idx")
        }
        val merged = AiTranslateClient.mergeOcrTranslations(regions, malformed)
        assertEquals(8, merged.size)
        assertEquals("「...だとしても...」", merged[0].translated)
        assertEquals("「なんで学校に来ないなんてことするの！？」", merged[1].translated)
        assertEquals("全部あんたのせいなんだから！！", merged[2].translated)
        assertEquals("「病気になるくらいいじめるのもよくないでしょ...", merged[3].translated)
        assertEquals("ま...とにかく", merged[4].translated)
        assertEquals("この件、あんたの両親としっかり話し合わないと...", merged[5].translated)
        assertEquals("！？", merged[6].translated)
        assertEquals("注：脱ぐ", merged[7].translated)
        assertFalse(merged[0].translated.contains("\"2\":"))
    }

    @Test
    fun mergeOcrTranslationsNeverDumpsMalformedJsonIntoFirstBubble() {
        val broken = """{ "bad": "oops", "unclosed": """
        val regions = listOf(
            LocalOcrDetectedRegion(1, "dialogue", TextBoxRect(0.1f, 0.1f, 0.3f, 0.3f), "原文1"),
            LocalOcrDetectedRegion(2, "dialogue", TextBoxRect(0.4f, 0.1f, 0.6f, 0.3f), "原文2"),
        )
        assertTrue(AiTranslateClient.looksLikeMalformedJsonObject(broken))
        assertFalse(AiTranslateClient.hasUsableOcrTranslation(broken))
        val merged = AiTranslateClient.mergeOcrTranslations(regions, broken)
        assertEquals("原文1", merged[0].translated)
        assertEquals("原文2", merged[1].translated)
    }

    @Test
    fun ocrTranslationRetriesWithHigherTemperatureWhenModelOutputsUnparseableJson() = runBlocking {
        val seenTemps = Collections.synchronizedList(ArrayList<Double>())
        val callCount = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            val reqText = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val temp = Regex("\"temperature\"\\s*:\\s*([0-9.]+)").find(reqText)?.groupValues?.get(1)?.toDoubleOrNull() ?: -1.0
            seenTemps.add(temp)
            val n = callCount.incrementAndGet()
            val payload = if (n == 1) {
                "{ \\\"bad\\\": \\\"oops\\\""
            } else {
                "{\\\"1\\\":\\\"重译成功\\\"}"
            }
            val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"$payload\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                .toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, sse.size.toLong())
            ex.responseBody.use { it.write(sse) }
        }
        server.start()
        val settings = AiTranslateSettings(
            enabled = true,
            provider = AiProviderPreset.BILIBILI_INDEX_TRANSLATE,
            baseUrl = "http://127.0.0.1:${server.address.port}/v1",
            model = AiProviderPreset.BILIBILI_ULTRA_FAST_MODEL,
        )
        val regions = listOf(LocalOcrDetectedRegion(1, "dialogue", TextBoxRect(0.1f, 0.1f, 0.3f, 0.3f), "テスト"))
        try {
            val res = AiTranslateClient.translateOcrRegionsStream(settings, regions, readingOrderRtl = true).getOrThrow()
            assertEquals("重译成功", res.items.single().translated)
            assertEquals(2, seenTemps.size)
            assertEquals(0.0, seenTemps[0], 0.001)
            assertTrue(seenTemps[1] >= 0.35, "重试应升温打破确定性畸形输出：seenTemps=$seenTemps")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun tolerantFlatJsonHandlesTrailingBracesAnnotationsCommasEscapesAndInvalidKeys() {
        val extraBrace = AiTranslateClient.parseFlatNumberedJsonMap("""{"1":"你好","2":"世界"}}""")
        assertEquals(mapOf(1 to "你好", 2 to "世界"), extraBrace)

        val trailingNote = AiTranslateClient.parseFlatNumberedJsonMap("""{"1":"你好","2":"世界"} 注：{参考}""")
        assertEquals(mapOf(1 to "你好", 2 to "世界"), trailingNote)

        val commaTime = AiTranslateClient.parseFlatNumberedJsonMap("""{"1":「Wait, 10:00 sharp!」,"2":"OK"}""")
        assertEquals(mapOf(1 to "「Wait, 10:00 sharp!」", 2 to "OK"), commaTime)

        val trailingComma = AiTranslateClient.parseFlatNumberedJsonMap("""{"1":「a」,}""")
        assertEquals(mapOf(1 to "「a」"), trailingComma)

        val badEscapes = AiTranslateClient.parseFlatNumberedJsonMap("""{"1":"C:\Users\alice\u-001\u0041"}""")
        assertEquals(mapOf(1 to "C:\\Users\\alice\\u-001A"), badEscapes)

        val nonStringStrict = AiTranslateClient.parseFlatNumberedJsonMap("""{"0":"zero","1":123,"2":true,"3":"ok"}""")
        assertEquals(mapOf(3 to "ok"), nonStringStrict)

        assertFalse(AiTranslateClient.hasUsableOcrTranslation("""{"99":"错位"}""", validIndices = setOf(1, 2)))
        assertTrue(AiTranslateClient.looksLikeMalformedJsonObject("Sure, here is JSON:\n```json\n{\"bad\": \"oops\"}\n```"))
        assertTrue(AiTranslateClient.looksLikeMalformedJsonObject("""[{"index":1,"translated":"截断"""))
    }

    @Test
    fun ocrTranslationRetriesOnTruncatedJsonAndResetsMalformedRetryAfter9bFallback() = runBlocking {
        // 1) 9B 首次返回损坏 JSON -> 升温重试 -> 9B 返回 504 回退 2B -> 2B 首次损坏 JSON 仍能升温重试成功
        val trace = Collections.synchronizedList(ArrayList<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var step = 0
        server.createContext("/v1/chat/completions") { ex ->
            val reqText = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val model = Regex("\"model\"\\s*:\\s*\"([^\"]+)\"").find(reqText)?.groupValues?.get(1).orEmpty()
            val temp = Regex("\"temperature\"\\s*:\\s*([0-9.]+)").find(reqText)?.groupValues?.get(1)?.toDoubleOrNull() ?: -1.0
            val cur = synchronized(trace) {
                trace.add("$model@$temp")
                step++
            }
            if (cur == 1) {
                val err = """{"error":{"message":"timeout"}}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(504, err.size.toLong())
                ex.responseBody.use { it.write(err) }
                return@createContext
            }
            val payload = when (cur) {
                0, 2 -> "{ \\\"bad\\\": \\\"oops\\\""
                else -> "{\\\"1\\\":\\\"回退后升温成功\\\"}"
            }
            val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"$payload\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                .toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, sse.size.toLong())
            ex.responseBody.use { it.write(sse) }
        }
        server.start()
        val settings = AiTranslateSettings(
            enabled = true,
            provider = AiProviderPreset.BILIBILI_INDEX_TRANSLATE,
            baseUrl = "http://127.0.0.1:${server.address.port}/v1",
            model = AiProviderPreset.BILIBILI_FAST_TEXT_MODEL,
        )
        val regions = listOf(LocalOcrDetectedRegion(1, "dialogue", TextBoxRect(0.1f, 0.1f, 0.3f, 0.3f), "テスト"))
        try {
            AiTranslateClient.resetBilibili9bCooldownForTest()
            val res = AiTranslateClient.translateOcrRegionsStream(settings, regions, readingOrderRtl = true).getOrThrow()
            assertTrue(res.usedFallbackModel)
            assertEquals("回退后升温成功", res.items.single().translated)
            assertEquals(4, trace.size, "应完整经历 9B(坏)->9B(504)->2B(坏)->2B(升温成功)：$trace")
            assertTrue(trace[3].startsWith("Index-Translate-2B@0.35"), "回退 2B 后应重新获得升温重试机会：$trace")
        } finally {
            AiTranslateClient.resetBilibili9bCooldownForTest()
            server.stop(0)
        }

        // 2) 截断无闭合 `}` 的残缺译文不应标记为正常完成写入缓存
        val truncServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        truncServer.createContext("/v1/chat/completions") { ex ->
            val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"{\\\"1\\\":\\\"只翻了一句\\\"\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                .toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, sse.size.toLong())
            ex.responseBody.use { it.write(sse) }
        }
        truncServer.start()
        val truncSettings = settings.copy(
            baseUrl = "http://127.0.0.1:${truncServer.address.port}/v1",
            model = AiProviderPreset.BILIBILI_ULTRA_FAST_MODEL,
        )
        val twoRegions = listOf(
            LocalOcrDetectedRegion(1, "dialogue", TextBoxRect(0.1f, 0.1f, 0.3f, 0.3f), "一"),
            LocalOcrDetectedRegion(2, "dialogue", TextBoxRect(0.4f, 0.1f, 0.6f, 0.3f), "二"),
        )
        try {
            val res = AiTranslateClient.translateOcrRegionsStream(truncSettings, twoRegions, readingOrderRtl = true).getOrThrow()
            assertEquals("length", res.finishReason, "缺闭合 } 且气泡未翻全时应标记 length 防止残缺结果入缓存")
        } finally {
            truncServer.stop(0)
        }
    }

    @Test
    fun glossaryParseEncodeMatchAndDynamicOcrInjection() = runBlocking {
        val raw = """
            領域展開 -> 领域展开
            五条悟=五条悟
            Gojo：五条
            # 呪術高専=咒术高专
            保持日漫口语语气
            領域展開=>领域展开新版
        """.trimIndent()
        val parsed = AiTranslateRules.parseGlossaryEntries(raw)
        assertEquals(5, parsed.size)
        assertEquals("領域展開", parsed[0].source)
        assertEquals("领域展开新版", parsed[0].target)
        assertFalse(parsed[3].enabled)
        assertEquals("", parsed[4].source)

        // JSON 编码无损保留含特殊字符的原词、自由规则与 # 开头原词
        val special = listOf(
            AiGlossaryEntry(source = "#HASH", target = "井号", enabled = true),
            AiGlossaryEntry(source = "A=B", target = "C->D", enabled = true),
            AiGlossaryEntry(source = "", target = "语气: 轻松幽默", enabled = true),
        )
        val specialEncoded = AiTranslateRules.encodeGlossaryEntries(special)
        assertTrue(specialEncoded.startsWith("["))
        assertEquals(special, AiTranslateRules.parseGlossaryEntries(specialEncoded))

        val encoded = AiTranslateRules.encodeGlossaryEntries(parsed)
        assertEquals(parsed, AiTranslateRules.parseGlossaryEntries(encoded))

        // NFKC 全半角、大小写、竖排换行去空白命中 + 英文词边界防误命中
        val matched = AiTranslateRules.matchGlossaryForTexts(
            "領域展開=领域展开\nGojo=五条\ngo=出发\n未出场词=译名\n# 停用词=停用\n保持口语",
            listOf("領 域\n展 開だ！", "ｇｏｊｏ", "going good"),
        )
        assertEquals(listOf("領域展開", "Gojo", ""), matched.map { it.source })

        // 无命中且无自由规则时返回空列表 -> 零 Token 额外开销
        val missed = AiTranslateRules.matchGlossaryForTexts("領域展開=领域展开", listOf("こんにちは"))
        assertTrue(missed.isEmpty())
        assertEquals("", AiTranslateRules.formatGlossaryPrompt(missed, english = true))

        // 视觉直译开关控制
        val sOff = AiTranslateSettings(customRules = "領域展開=领域展开\n口语化", glossaryInVision = false)
        assertEquals("口语化", AiTranslateRules.buildVisionGlossaryText(sOff))
        val sOn = sOff.copy(glossaryInVision = true)
        assertTrue(AiTranslateRules.buildVisionGlossaryText(sOn).contains("領域展開->领域展开"))

        // 验证 B站 OCR 路线仅在命中时注入 Mandatory glossary
        val capturedBodies = Collections.synchronizedList(ArrayList<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            capturedBodies += ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"{\\\"1\\\":\\\"译文\\\"}\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                .toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, sse.size.toLong())
            ex.responseBody.use { it.write(sse) }
        }
        server.start()
        try {
            val base = AiTranslateSettings(
                enabled = true,
                provider = AiProviderPreset.BILIBILI_INDEX_TRANSLATE,
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                model = AiProviderPreset.BILIBILI_ULTRA_FAST_MODEL,
                customRules = "領域展開=领域展开",
            )
            AiTranslateClient.translateOcrRegionsStream(
                base,
                listOf(LocalOcrDetectedRegion(1, "dialogue", TextBoxRect(0f, 0f, 0.2f, 0.2f), "おはよう")),
                readingOrderRtl = true,
            ).getOrThrow()
            AiTranslateClient.translateOcrRegionsStream(
                base,
                listOf(LocalOcrDetectedRegion(1, "dialogue", TextBoxRect(0f, 0f, 0.2f, 0.2f), "領域展開！")),
                readingOrderRtl = true,
            ).getOrThrow()

            assertFalse(capturedBodies[0].contains("Mandatory glossary"), "未命中术语时不应注入提示词")
            assertTrue(capturedBodies[1].contains("Mandatory glossary"), "命中术语时应动态注入提示词")
            assertTrue(capturedBodies[1].contains("領域展開->领域展开"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun suggestedNamesParserAndHeuristicWorkWithoutBreakingMainTranslation() {
        val raw = """{"items":[{"index":1,"translated":"你好，五条！"}],"names":[{"original":"五条悟","translated":"五条悟"},{"s":"夏油傑","t":"夏油杰"},"伏黒恵"]}"""
        val parsed = AiTranslateClient.parseSuggestedNames(raw)
        assertEquals(3, parsed.size)
        assertEquals("五条悟", parsed[0].original)
        assertEquals("五条悟", parsed[0].translated)
        assertEquals("夏油傑", parsed[1].original)
        assertEquals("夏油杰", parsed[1].translated)
        assertEquals("伏黒恵", parsed[2].original)
        assertEquals("", parsed[2].translated)

        assertTrue(AiTranslateClient.parseSuggestedNames("""{"names": "broken"}""").isEmpty())
        assertTrue(AiTranslateClient.parseSuggestedNames("""{"1":"你好"}""").isEmpty())
        val mixedMalformed = AiTranslateClient.parseSuggestedNames("""{"names":[{"original":["bad"],"translated":"坏"},{"original":"虎杖悠仁","translated":"虎杖悠仁"}]}""")
        assertEquals(listOf(AiSuggestedName("虎杖悠仁", "虎杖悠仁")), mixedMalformed)

        val heuristic = AiTranslateClient.extractHeuristicSuggestedNames(
            listOf(
                AiTranslateItem(1, "dialogue", "五条さん、スマホ見てよ！", "五条先生，看手机啊！"),
                AiTranslateItem(2, "dialogue", "ヤバ、ルフィ来た", "糟了，路飞来了"),
                AiTranslateItem(3, "dialogue", "Hey, meet John Wick tonight!", "嘿，今晚见约翰·威克！"),
            ),
        )
        val originals = heuristic.map { it.original }
        assertTrue("五条" in originals)
        assertTrue("ルフィ" in originals)
        assertTrue("John Wick" in originals)
        assertFalse("スマホ" in originals)
        assertFalse("ヤバ" in originals)
        assertFalse("Hey" in originals)
    }

    @Test
    fun ocrParserRecoversNumberedLinesAndBlocksCollapsedSingleBubble() {
        val valid = setOf(1, 2, 3)

        // 1. 忽略 JSON 改输出编号行时，应精准还原至每个气泡而非全塞入 #1
        val numbered = "1. 你好！\n2. 怎么了？\n3. 没事。"
        val parsedNumbered = AiTranslateClient.parseOcrTranslationOnce(numbered, alreadySplitThink = true, validIndices = valid)
        assertTrue(parsedNumbered.hasUsableMatch)
        assertEquals(mapOf(1 to "你好！", 2 to "怎么了？", 3 to "没事。"), parsedNumbered.flatMap)

        // 2. 模型把全部气泡按换行塞进 "1" 且行数恰好等于气泡数时，无损拆回各气泡
        val collapsedRecoverable = """{"1":"第一句\n第二句\n第三句"}"""
        val parsedRecovered = AiTranslateClient.parseOcrTranslationOnce(collapsedRecoverable, alreadySplitThink = true, validIndices = valid)
        assertTrue(parsedRecovered.hasUsableMatch)
        assertEquals(mapOf(1 to "第一句", 2 to "第二句", 3 to "第三句"), parsedRecovered.flatMap)

        // 3. 模型把全部气泡塞进 "1" 且行数不匹配无法无损拆解时，拒绝落泡并标记 looksMalformed 以触发重试
        val collapsedUnrecoverable = """{"1":"第一句\n第二句，把第三句也合在一起了"}"""
        val parsedRejected = AiTranslateClient.parseOcrTranslationOnce(collapsedUnrecoverable, alreadySplitThink = true, validIndices = valid)
        assertFalse(parsedRejected.hasUsableMatch)
        assertTrue(parsedRejected.looksMalformed)
        assertTrue(parsedRejected.flatMap.isEmpty())
    }

    @Test
    fun visionPromptOmitsNamesFieldToPreserveCompactStructure() {
        val prompt = AiTranslateRules.buildSystemPrompt(
            targetLang = TranslateTargetLang.ZH_CN,
            mode = AiTranslateMode.FULL_PAGE,
            readingOrderRtl = true,
            customRules = "",
        )
        assertFalse(prompt.contains("\"names\""), "系统提示词不应要求模型输出 names 字段干扰主翻译结构")
    }
}
