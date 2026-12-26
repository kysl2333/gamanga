package app.gamanga.desktop

import androidx.compose.ui.graphics.asComposeImageBitmap
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.translate.AiProviderPreset
import app.gamanga.desktop.core.translate.AiReasoningEffort
import app.gamanga.desktop.core.translate.AiTranslateCache
import app.gamanga.desktop.core.translate.AiTranslateClient
import app.gamanga.desktop.core.translate.AiTranslateItem
import app.gamanga.desktop.core.translate.AiTranslateMode
import app.gamanga.desktop.core.translate.AiTranslateResult
import app.gamanga.desktop.core.translate.AiTranslateRules
import app.gamanga.desktop.core.translate.AiTranslateSettings
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.core.translate.LocalOcrPackId
import app.gamanga.desktop.core.translate.LocalOcrPluginCatalog
import app.gamanga.desktop.core.translate.LocalOcrSettings
import app.gamanga.desktop.core.translate.OcrRecognizerTier
import app.gamanga.desktop.core.translate.PluginDownloadMirror
import app.gamanga.desktop.core.translate.TextBoxRect
import app.gamanga.desktop.core.translate.TranslateTargetLang
import app.gamanga.desktop.core.translate.TranslateTextDirection
import app.gamanga.desktop.core.translate.computeContinuousPrefetchPages
import app.gamanga.desktop.core.translate.computePrefetchBudget
import app.gamanga.desktop.core.translate.shouldAutoRetranslateOnOptionChange
import app.gamanga.desktop.model.CropRect
import app.gamanga.desktop.model.ReaderRotation
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Color
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect as SkRect
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginAndTranslateTest {

    @Test
    fun pluginPathValidationRejectsNonAsciiAndDriveRoot() {
        assertNull(PluginPaths.validatePluginRootPath("D:\\GamangaPlugins"))
        assertNotNull(PluginPaths.validatePluginRootPath("D:\\漫画插件\\plugins"))
        assertNotNull(PluginPaths.validatePluginRootPath("   "))
        assertTrue(PluginPaths.isPureAsciiPath("C:\\ProgramData\\Gamanga\\plugins"))
        assertFalse(PluginPaths.isPureAsciiPath("C:\\Users\\张三\\AppData\\Local\\Gamanga\\plugins"))
    }

    @Test
    fun pluginRootFallsBackToPureAsciiCandidateWhenLocalAppDataHasChinese() {
        val chineseLocal = File("C:\\Users\\张三\\AppData\\Local\\Gamanga\\plugins")
        val asciiProgramData = File("C:\\ProgramData\\Gamanga\\plugins")
        val resolved = PluginPaths.resolvePluginRootDir(
            customRoot = null,
            envCandidates = listOf(chineseLocal, asciiProgramData),
            canWrite = { true },
        )
        assertEquals(asciiProgramData.absolutePath, resolved.absolutePath)
    }

    @Test
    fun readerRotationCyclesCleanlyAndNormalizesDegrees() {
        assertEquals(ReaderRotation.DEG_90, ReaderRotation.DEG_0.rotateClockwise())
        assertEquals(ReaderRotation.DEG_180, ReaderRotation.DEG_90.rotateClockwise())
        assertEquals(ReaderRotation.DEG_270, ReaderRotation.DEG_180.rotateClockwise())
        assertEquals(ReaderRotation.DEG_0, ReaderRotation.DEG_270.rotateClockwise())

        assertEquals(ReaderRotation.DEG_270, ReaderRotation.DEG_0.rotateCounterClockwise())
        assertEquals(ReaderRotation.DEG_0, ReaderRotation.DEG_90.rotateCounterClockwise())

        assertTrue(ReaderRotation.DEG_90.isQuarterTurn)
        assertTrue(ReaderRotation.DEG_270.isQuarterTurn)
        assertFalse(ReaderRotation.DEG_0.isQuarterTurn)
        assertFalse(ReaderRotation.DEG_180.isQuarterTurn)

        assertEquals(ReaderRotation.DEG_270, ReaderRotation.ofDegrees(-90))
        assertEquals(ReaderRotation.DEG_90, ReaderRotation.of("90"))
        assertEquals(ReaderRotation.DEG_180, ReaderRotation.of("DEG_180"))
        assertEquals(ReaderRotation.DEG_0, ReaderRotation.of("invalid"))
    }

    @Test
    fun providerPresetsIncludeOpenAiXiaomiDeepSeekAndGemini() {
        val ids = AiProviderPreset.entries.map { it.id }.toSet()
        assertTrue("openai" in ids)
        assertTrue("xiaomi_mimo" in ids)
        assertTrue("xiaomi_mimo_tp" in ids)
        assertTrue("deepseek" in ids)
        assertTrue("gemini" in ids)
        assertTrue("custom" in ids)
        assertEquals("https://api.xiaomimimo.com/v1", AiProviderPreset.XIAOMI_MIMO.baseUrl)
        assertEquals("https://api.deepseek.com/v1", AiProviderPreset.DEEPSEEK.baseUrl)
    }

    @Test
    fun unifiedTranslationRulesRespectReadingOrderAndCustomGlossary() {
        val rtlPrompt = AiTranslateRules.buildSystemPrompt(
            targetLang = TranslateTargetLang.ZH_CN,
            mode = AiTranslateMode.FULL_PAGE,
            readingOrderRtl = true,
            customRules = "主角名统一译为程肖宇",
        )
        assertTrue(rtlPrompt.contains("从右到左"))
        assertTrue(rtlPrompt.contains("简体中文"))
        assertTrue(rtlPrompt.contains("主角名统一译为程肖宇"))

        val regionPrompt = AiTranslateRules.buildSystemPrompt(
            targetLang = TranslateTargetLang.EN,
            mode = AiTranslateMode.REGION,
            readingOrderRtl = false,
        )
        assertTrue(regionPrompt.contains("框选区域"))
        assertTrue(regionPrompt.contains("English"))
    }

    @Test
    fun chatCompletionsUrlNormalizationHandlesTrailingSlashAndFullEndpoint() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            AiTranslateClient.resolveChatCompletionsUrl("https://api.openai.com/v1/"),
        )
        assertEquals(
            "https://api.xiaomimimo.com/v1/chat/completions",
            AiTranslateClient.resolveChatCompletionsUrl("https://api.xiaomimimo.com/v1/chat/completions"),
        )
        assertEquals("", AiTranslateClient.resolveChatCompletionsUrl("  "))
    }

    @Test
    fun parseTranslationItemsHandlesJsonFenceAndPlainTextFallback() {
        val fenced = """
            ```json
            {"items":[
              {"index":1,"kind":"dialogue","original":"いくぞ！","translated":"上吧！"},
              {"index":2,"kind":"narration","original":"翌朝","translated":"次日清晨"}
            ]}
            ```
        """.trimIndent()
        val parsed = AiTranslateClient.parseTranslationItems(fenced)
        assertEquals(2, parsed.size)
        assertEquals("上吧！", parsed[0].translated)
        assertEquals("narration", parsed[1].kind)

        val fallback = AiTranslateClient.parseTranslationItems("1. 别跑！\n2. 站住！")
        assertEquals(2, fallback.size)
        assertEquals("1. 别跑！", fallback[0].translated)
    }

    @Test
    fun translateCacheStoresAndRetrievesByPageAndCrop() {
        AiTranslateCache.clear()
        val k1 = AiTranslateCache.key("https://example.com/1.jpg", AiTranslateMode.FULL_PAGE, null, TranslateTargetLang.ZH_CN, "mimo-v2.6-pro")
        val k2 = AiTranslateCache.key("https://example.com/1.jpg", AiTranslateMode.REGION, CropRect(0.1f, 0.2f, 0.5f, 0.6f), TranslateTargetLang.ZH_CN, "mimo-v2.6-pro")
        val sample = AiTranslateResult(
            items = listOf(AiTranslateItem(1, "dialogue", "テスト", "测试")),
            rawText = "{}",
            elapsedMs = 120L,
            model = "mimo-v2.6-pro",
        )
        AiTranslateCache.put(k1, sample)
        assertEquals(sample, AiTranslateCache.get(k1))
        assertNull(AiTranslateCache.get(k2))
    }

    @Test
    fun modelsUrlAndModelListParsingWorkAcrossOpenAiCompatibleFormats() {
        assertEquals(
            "https://api.openai.com/v1/models",
            AiTranslateClient.resolveModelsUrl("https://api.openai.com/v1/"),
        )
        assertEquals(
            "https://api.xiaomimimo.com/v1/models",
            AiTranslateClient.resolveModelsUrl("https://api.xiaomimimo.com/v1/chat/completions"),
        )
        val parsed = AiTranslateClient.parseModelIds(
            """{"data":[{"id":"gpt-4o-mini"},{"id":"mimo-v2.6-pro"},{"id":"gpt-4o-mini"}]}"""
        )
        assertEquals(listOf("gpt-4o-mini", "mimo-v2.6-pro"), parsed)
    }

    @Test
    fun thinkingExtractionAndBoxCoordinateRemappingWorkCleanly() {
        val respJson = """
            {
              "choices": [{
                "finish_reason": "stop",
                "message": {
                  "reasoning_content": "先看右侧气泡，再看左侧气泡。",
                  "content": "<think>确认标点</think>```json\n{\"items\":[{\"index\":1,\"kind\":\"dialogue\",\"box\":[100,500,400,900],\"original\":\"好吧\",\"translated\":\"よし\"}]}\n```"
                }
              }]
            }
        """.trimIndent()
        val parts = AiTranslateClient.extractAssistantResponse(respJson)
        assertEquals("先看右侧气泡，再看左侧气泡。", parts.reasoning)
        assertEquals("stop", parts.finishReason)
        val (inlineThink, clean) = AiTranslateClient.splitThinkTags(parts.content)
        assertEquals("确认标点", inlineThink)

        val crop = CropRect(left = 0.2f, top = 0.4f, right = 0.8f, bottom = 0.9f)
        val items = AiTranslateClient.parseTranslationItems(clean, cropRect = crop)
        assertEquals(1, items.size)
        val box = assertNotNull(items[0].box)
        // crop width=0.6, height=0.5; raw box left=0.5, right=0.9 -> full left=0.5, right=0.74
        assertEquals(0.5f, box.left, 0.001f)
        assertEquals(0.45f, box.top, 0.001f)
        assertEquals(0.74f, box.right, 0.001f)
        assertEquals(0.6f, box.bottom, 0.001f)
    }

    @Test
    fun reasoningEffortDefaultsToOffAndSseDeltaParsesThinkingAndContent() {
        assertEquals(AiReasoningEffort.OFF, AiReasoningEffort.of(null))
        assertEquals(AiReasoningEffort.OFF, AiReasoningEffort.of("none"))
        assertEquals(AiReasoningEffort.HIGH, AiReasoningEffort.of("high"))
        assertEquals(AiReasoningEffort.OFF, AiTranslateSettings(thinkingEnabled = false, reasoningEffort = AiReasoningEffort.HIGH).effectiveReasoningEffort)
        assertEquals(AiReasoningEffort.MEDIUM, AiTranslateSettings(thinkingEnabled = true, reasoningEffort = AiReasoningEffort.MEDIUM).effectiveReasoningEffort)
        assertFalse(AiTranslateSettings().thinkingEnabled)
        assertEquals(AiReasoningEffort.OFF, AiTranslateSettings().reasoningEffort)
        assertEquals(AiReasoningEffort.OFF, AiTranslateSettings().effectiveReasoningEffort)
        assertEquals(false, AiTranslateSettings().translateTwoPages)

        val sseThinking = AiTranslateClient.parseSseDelta(
            """{"choices":[{"delta":{"reasoning_content":"先扫描右上气泡"},"finish_reason":null}]}"""
        )
        assertNotNull(sseThinking)
        assertEquals("先扫描右上气泡", sseThinking.reasoning)
        assertEquals("", sseThinking.content)

        val sseAnswer = AiTranslateClient.parseSseDelta(
            """{"choices":[{"delta":{"content":"{\"items\":[]}"},"finish_reason":"stop"}]}"""
        )
        assertNotNull(sseAnswer)
        assertEquals("{\"items\":[]}", sseAnswer.content)
        assertEquals("stop", sseAnswer.finishReason)

        val box2dItems = AiTranslateClient.parseTranslationItems(
            """{"items":[{"index":1,"kind":"dialogue","box_2d":[200,100,400,300],"original":"はい","translated":"好的"}]}"""
        )
        assertEquals(1, box2dItems.size)
        val b = assertNotNull(box2dItems[0].box)
        assertEquals(0.1f, b.left, 0.001f)
        assertEquals(0.2f, b.top, 0.001f)
    }

    @Test
    fun translatePayloadRespectsThinkingToggleProviderAndFreeMode() {
        val offPayload = AiTranslateClient.buildTranslatePayload(
            settings = AiTranslateSettings(
                provider = AiProviderPreset.OPENAI,
                model = "gpt-4o-mini",
                thinkingEnabled = false,
                reasoningEffort = AiReasoningEffort.OFF,
            ),
            dataUrl = "data:image/jpeg;base64,AA==",
            systemPrompt = "sys",
            userPrompt = "usr",
            stream = true,
            includeReasoningEffort = true,
            includeMaxTokens = true,
            includeEnableThinking = true,
        )
        assertTrue(offPayload.contains("\"reasoning_effort\":\"none\""))
        assertTrue(offPayload.contains("\"temperature\":0.2"))
        assertFalse(offPayload.contains("\"enable_thinking\""))

        val qwenHighPayload = AiTranslateClient.buildTranslatePayload(
            settings = AiTranslateSettings(
                provider = AiProviderPreset.QWEN,
                model = "qwen3-vl-plus",
                thinkingEnabled = true,
                reasoningEffort = AiReasoningEffort.HIGH,
            ),
            dataUrl = "data:image/jpeg;base64,AA==",
            systemPrompt = "sys",
            userPrompt = "usr",
            stream = true,
            includeReasoningEffort = true,
            includeMaxTokens = true,
            includeEnableThinking = true,
        )
        assertTrue(qwenHighPayload.contains("\"reasoning_effort\":\"high\""))
        assertTrue(qwenHighPayload.contains("\"enable_thinking\":true"))
        assertFalse(qwenHighPayload.contains("\"temperature\""))

        val freePayload = AiTranslateClient.buildTranslatePayload(
            settings = AiTranslateSettings(
                provider = AiProviderPreset.BILIBILI_INDEX_TRANSLATE,
                model = "index-translate",
                thinkingEnabled = true,
                reasoningEffort = AiReasoningEffort.HIGH,
            ),
            dataUrl = "data:image/jpeg;base64,AA==",
            systemPrompt = "sys",
            userPrompt = "usr",
            stream = true,
            includeReasoningEffort = true,
            includeMaxTokens = true,
            includeEnableThinking = true,
        )
        assertFalse(freePayload.contains("\"reasoning_effort\""))
        assertFalse(freePayload.contains("\"enable_thinking\""))
        assertTrue(freePayload.contains("\"temperature\":0.2"))
    }

    @Test
    fun splitThinkTagsAndSseDeltaHandleEdgeCasesSafely() {
        val (orphanThink, orphanClean) = AiTranslateClient.splitThinkTags("先分析上下文</think>{\"items\":[]}")
        assertEquals("先分析上下文", orphanThink)
        assertEquals("{\"items\":[]}", orphanClean)

        val (unclosedThink, unclosedClean) = AiTranslateClient.splitThinkTags("<think>正在推理中…")
        assertEquals("正在推理中…", unclosedThink)
        assertEquals("", unclosedClean)

        val nonPrimitiveReasoning = AiTranslateClient.parseSseDelta(
            """{"choices":[{"delta":{"reasoning":{"steps":["a"]},"content":"ok"},"finish_reason":null}]}"""
        )
        assertNotNull(nonPrimitiveReasoning)
        assertEquals("", nonPrimitiveReasoning.reasoning)
        assertEquals("ok", nonPrimitiveReasoning.content)

        val fallbackReasoning = AiTranslateClient.parseSseDelta(
            """{"choices":[{"delta":{"reasoning_content":"","reasoning":"fallback思考"},"finish_reason":null}]}"""
        )
        assertNotNull(fallbackReasoning)
        assertEquals("fallback思考", fallbackReasoning.reasoning)
    }

    @Test
    fun prefetchRequiresContinuousAndPromptEnforcesTargetLanguage() {
        assertFalse(AiTranslateSettings(continuousTranslate = false, translateTwoPages = true).effectivePrefetchNext)
        assertTrue(AiTranslateSettings(continuousTranslate = true, translateTwoPages = true).effectivePrefetchNext)
        assertFalse(AiTranslateSettings(continuousTranslate = true, translateTwoPages = false).effectivePrefetchNext)

        val jaSystem = AiTranslateRules.buildSystemPrompt(
            targetLang = TranslateTargetLang.JA,
            mode = AiTranslateMode.FULL_PAGE,
            readingOrderRtl = true,
        )
        assertFalse(jaSystem.contains("漫画汉化"))
        assertTrue(jaSystem.contains("目标语言绝对锁定"))
        assertTrue(jaSystem.contains("日本語"))
        assertTrue(jaSystem.contains("忽略外部拟声词"))

        val filtered = AiTranslateClient.parseTranslationItems(
            """{"items":[
                {"index":1,"kind":"dialogue","original":"普通の剣じゃ","translated":"普通的剑可不行"},
                {"index":2,"kind":"sfx","original":"ケケケ","translated":"桀桀桀"},
                {"index":3,"kind":"narration","original":"翌朝","translated":"次日清晨"}
            ]}"""
        )
        assertEquals(2, filtered.size)
        assertEquals(1, filtered[0].index)
        assertEquals("dialogue", filtered[0].kind)
        assertEquals(2, filtered[1].index)
        assertEquals("narration", filtered[1].kind)

        val jaRegionUser = AiTranslateRules.buildUserInstruction(AiTranslateMode.REGION, TranslateTargetLang.JA)
        assertTrue(jaRegionUser.contains("日本語のみで出力"))
        assertTrue(jaRegionUser.contains("最顶字到最底字"))
    }

    @Test
    fun refineItemsExpandsTruncatedVerticalTextInsideCropBounds() {
        // 构造 200x200 白底气泡画布，在 x=40..90, y=20..160 处画深色竖排文字条带
        val skia = Bitmap()
        skia.allocPixels(ImageInfo.makeN32Premul(200, 200))
        Canvas(skia).apply {
            clear(Color.WHITE)
            val ink = Paint().apply { color = Color.BLACK }
            // 在气泡内部绘制模拟竖排文字块（中间有字间距，左右留白）
            for (rowY in 25..150 step 18) {
                drawRect(SkRect.makeXYWH(52f, rowY.toFloat(), 24f, 12f), ink)
            }
        }
        val composeBmp = skia.asComposeImageBitmap()
        // 模型仅框住顶部一小截 y=20..60 (0.10..0.30)，框选区域为 y=0.05..0.90
        val rawItem = AiTranslateItem(
            index = 1,
            kind = "dialogue",
            original = "测试",
            translated = "テスト",
            box = TextBoxRect(left = 0.20f, top = 0.10f, right = 0.45f, bottom = 0.30f),
        )
        val refined = AiTranslateClient.refineItemsWithBitmap(
            items = listOf(rawItem),
            bitmap = composeBmp,
            cropBounds = CropRect(left = 0.10f, top = 0.05f, right = 0.90f, bottom = 0.90f),
        )
        val box = assertNotNull(refined.first().box)
        assertTrue(box.bottom > 0.72f, "期望向下吸附覆盖整段竖排文字，实际 bottom=${box.bottom}")
    }

    @Test
    fun resolveOverlappingBoxesSeparatesStackedBubblesAndClosedBubbleStaysBounded() {
        val stacked = listOf(
            AiTranslateItem(
                index = 1,
                kind = "dialogue",
                original = "A",
                translated = "第一句",
                box = TextBoxRect(left = 0.60f, top = 0.20f, right = 0.85f, bottom = 0.45f),
            ),
            AiTranslateItem(
                index = 2,
                kind = "dialogue",
                original = "B",
                translated = "第二句",
                box = TextBoxRect(left = 0.68f, top = 0.22f, right = 0.92f, bottom = 0.46f),
            ),
        )
        val separated = AiTranslateClient.resolveOverlappingBoxes(stacked)
        val b1 = assertNotNull(separated[0].box)
        val b2 = assertNotNull(separated[1].box)
        assertTrue(b1.right <= b2.left, "期望水平错开避免叠加，实际 b1.right=${b1.right}, b2.left=${b2.left}")

        // 构造带黑色边框的封闭白色气泡（周围为灰底画面），验证泛洪填充仅贴合气泡内腔并标记 isOval=true
        val skia = Bitmap()
        skia.allocPixels(ImageInfo.makeN32Premul(200, 200))
        Canvas(skia).apply {
            clear(Color.makeRGB(120, 120, 120))
            val border = Paint().apply { color = Color.BLACK }
            val fill = Paint().apply { color = Color.WHITE }
            drawOval(SkRect.makeLTRB(50f, 40f, 150f, 140f), border)
            drawOval(SkRect.makeLTRB(56f, 46f, 144f, 134f), fill)
            drawRect(SkRect.makeXYWH(92f, 70f, 16f, 40f), border)
        }
        val refined = AiTranslateClient.refineItemsWithBitmap(
            items = listOf(
                AiTranslateItem(
                    index = 1,
                    kind = "dialogue",
                    original = "你好",
                    translated = "こんにちは",
                    box = TextBoxRect(left = 0.36f, top = 0.30f, right = 0.64f, bottom = 0.60f),
                ),
            ),
            bitmap = skia.asComposeImageBitmap(),
        )
        val item = refined.first()
        val rb = assertNotNull(item.box)
        assertTrue(item.isOval, "封闭气泡应识别为椭圆覆盖")
        assertTrue(rb.left >= 0.25f && rb.right <= 0.76f, "不应越过黑边外溢，实际 [${rb.left}, ${rb.right}]")
        assertTrue(rb.top >= 0.20f && rb.bottom <= 0.71f, "不应越过黑边外溢，实际 [${rb.top}, ${rb.bottom}]")
    }

    @Test
    fun bilibiliIndexTranslateWorksWithoutApiKey() {
        val preset = AiProviderPreset.BILIBILI_INDEX_TRANSLATE
        assertFalse(preset.requiresApiKey)
        assertEquals("https://index-translate.bilibili.com/v1", preset.baseUrl)
        val settings = AiTranslateSettings(
            provider = preset,
            baseUrl = preset.baseUrl,
            apiKey = "",
            model = preset.defaultModel,
        )
        assertTrue(settings.isReady)
        assertEquals("index", settings.effectiveApiKey)
    }

    @Test
    fun localOcrCatalogMirrorOrderingAndActivationGating() {
        val packs = LocalOcrPluginCatalog.packs
        assertEquals(3, packs.count { it.requiredForBase })
        val optionals = packs.filterNot { it.requiredForBase }.map { it.id }.toSet()
        assertEquals(
            setOf(
                LocalOcrPackId.INPAINT_LAMA_INT8,
                LocalOcrPackId.DETECTOR_FAST,
                LocalOcrPackId.PANEL_DETECTOR,
            ),
            optionals,
        )
        assertTrue(packs.none { it.id == LocalOcrPackId.OCR_HAYAI_V27_QUANT })
        assertEquals(listOf(OcrRecognizerTier.PPOCR_V6_SMALL), OcrRecognizerTier.selectableEntries)
        assertEquals(OcrRecognizerTier.PPOCR_V6_SMALL, OcrRecognizerTier.of(OcrRecognizerTier.HAYAI_V27_QUANT.id))
        assertEquals(
            OcrRecognizerTier.PPOCR_V6_SMALL,
            LocalOcrClient.resolveEffectiveRecognizerTier(LocalOcrSettings(recognizerTier = OcrRecognizerTier.HAYAI_V27_QUANT)),
        )
        assertTrue(packs.none { it.title.contains("manga-ocr", ignoreCase = true) })

        val sampleArtifact = LocalOcrPluginCatalog.specOf(LocalOcrPackId.INPAINT_LAMA_INT8).files.first()
        val domesticUrls = LocalOcrPluginCatalog.resolveDownloadUrls(sampleArtifact, PluginDownloadMirror.DOMESTIC_FIRST)
        assertTrue(domesticUrls.first().contains("hf-mirror.com"))
        assertTrue(domesticUrls.last().contains("huggingface.co"))

        val officialUrls = LocalOcrPluginCatalog.resolveDownloadUrls(sampleArtifact, PluginDownloadMirror.OFFICIAL_HF)
        assertTrue(officialUrls.first().contains("huggingface.co"))

        val v6Rec = LocalOcrPluginCatalog.specOf(LocalOcrPackId.PPOCR_V6_SMALL).files.last()
        val v6Domestic = LocalOcrPluginCatalog.resolveDownloadUrls(v6Rec, PluginDownloadMirror.DOMESTIC_FIRST)
        assertTrue(v6Domestic.first().contains("modelscope.cn"))
        assertTrue(v6Domestic.any { it.contains("hf-mirror.com") })
        assertTrue(v6Rec.sha256.length == 64)

        val readyAi = AiTranslateSettings(
            enabled = true,
            provider = AiProviderPreset.BILIBILI_INDEX_TRANSLATE,
            baseUrl = AiProviderPreset.BILIBILI_INDEX_TRANSLATE.baseUrl,
            apiKey = "",
            model = AiProviderPreset.BILIBILI_INDEX_TRANSLATE.defaultModel,
        )
        val unreadyAi = AiTranslateSettings(enabled = true, provider = AiProviderPreset.OPENAI, apiKey = "")
        val ocrOn = LocalOcrSettings(enabled = true)
        val ocrOff = LocalOcrSettings(enabled = false)

        assertTrue(LocalOcrClient.canActivate(readyAi, ocrOn, baseReady = true))
        assertFalse(LocalOcrClient.canActivate(readyAi.copy(enabled = false), ocrOn, baseReady = true))
        assertFalse(LocalOcrClient.canActivate(unreadyAi, ocrOn, baseReady = true))
        assertFalse(LocalOcrClient.canActivate(readyAi, ocrOff, baseReady = true))
        assertFalse(LocalOcrClient.canActivate(readyAi, ocrOn, baseReady = false))

        val report = LocalOcrClient.parseAnalyzeResponse(
            """{"ok":true,"provider":"directml","elapsed_ms":42,"regions":[{"index":1,"kind":"dialogue","box":[0.1,0.2,0.5,0.6],"text":"こんにちは","confidence":0.95,"is_white_bubble":true}]}"""
        )
        assertEquals("directml", report.providerUsed)
        assertEquals(42L, report.elapsedMs)
        assertEquals(1, report.regions.size)
        assertEquals("こんにちは", report.regions.first().text)

        val merged = AiTranslateClient.mergeOcrTranslations(
            regions = listOf(
                report.regions.first(),
                report.regions.first().copy(
                    index = 2,
                    text = "ありがとう",
                    isWhiteBubble = false,
                    inpaintPatchPath = "C:\\temp\\patch_2.png",
                ),
            ),
            rawLlmText = """{"items":[{"index":1,"translated":"你好"},{"index":2,"translated":"谢谢"}]}""",
        )
        assertEquals(2, merged.size)
        assertEquals("你好", merged[0].translated)
        assertTrue(merged[0].isOval)
        assertNull(merged[0].inpaintPatchPath)
        assertEquals("谢谢", merged[1].translated)
        assertFalse(merged[1].isOval)
        assertEquals("C:\\temp\\patch_2.png", merged[1].inpaintPatchPath)

        val partialMerged = AiTranslateClient.mergeOcrTranslations(
            regions = listOf(
                report.regions.first().copy(index = 1, text = "一"),
                report.regions.first().copy(index = 2, text = "二"),
                report.regions.first().copy(index = 3, text = "三"),
            ),
            rawLlmText = """{"items":[{"index":1,"translated":"壹"},{"index":3,"translated":"叁"}]}""",
        )
        assertEquals("壹", partialMerged[0].translated)
        assertEquals("二", partialMerged[1].translated)
        assertEquals("叁", partialMerged[2].translated)

        val flatMerged = AiTranslateClient.mergeOcrTranslations(
            regions = listOf(
                report.regions.first().copy(index = 1, text = "好棒！"),
                report.regions.first().copy(index = 2, text = "新的流行嗎？"),
            ),
            rawLlmText = """{"1":"おほっ！","2":"新しい流行り？"}""",
        )
        assertEquals("おほっ！", flatMerged[0].translated)
        assertEquals("新しい流行り？", flatMerged[1].translated)

        // 合法 JSON 中 #1 与 #3 吞入误转义的内嵌键值对时，应无损拆解回全部 19 个独立气泡
        val regions19 = (1..19).map { idx ->
            report.regions.first().copy(index = idx, text = "EN_$idx")
        }
        val embeddedTail = (4..19).joinToString("") { idx -> """\", \"$idx\": \"译文$idx""" }
        val escapedBundleJson = """{"1":"译文1\", \"2\": \"译文2","3":"译文3$embeddedTail"}"""
        val parsed19 = AiTranslateClient.parseOcrTranslationOnce(
            raw = escapedBundleJson,
            validIndices = (1..19).toSet(),
        )
        assertEquals(19, parsed19.flatMap.size)
        val merged19 = AiTranslateClient.mergeOcrTranslations(regions19, escapedBundleJson)
        (1..19).forEach { idx ->
            assertEquals("译文$idx", merged19[idx - 1].translated)
            assertFalse(merged19[idx - 1].translated.contains("\", \""))
        }

        // 流式增量解析与正常标点防误拆
        val incremental = AiTranslateClient.extractIncrementalOcrMap(
            raw = escapedBundleJson,
            validIndices = (1..19).toSet(),
        )
        assertEquals(19, incremental.size)
        assertEquals("译文19", incremental[19])
        val normalPunct = """{"1":"「等一下，2:00前必须到！」她说，然后笑了。","2":"好吧，没问题"}"""
        val safeNormal = AiTranslateClient.parseOcrTranslationOnce(normalPunct, validIndices = setOf(1, 2))
        assertEquals(2, safeNormal.flatMap.size)
        assertEquals("「等一下，2:00前必须到！」她说，然后笑了。", safeNormal.flatMap[1])
        assertEquals("好吧，没问题", safeNormal.flatMap[2])

        val fakeOpenAiKey = "sk-" + "test1234567890abcdef"
        val fakeTokenPlanKey = "tp-" + "abcdef1234567890"
        val redacted = app.gamanga.desktop.core.sanitizeText(
            "Authorization: Bearer $fakeOpenAiKey key=$fakeTokenPlanKey dpapi:v1:AAAA== path=C:\\Users\\alice\\AppData",
            userName = "alice",
            homeDir = "C:\\Users\\alice",
        )
        assertFalse(redacted.contains(fakeOpenAiKey))
        assertFalse(redacted.contains(fakeTokenPlanKey))
        assertFalse(redacted.contains("AAAA=="))
        assertFalse(redacted.contains("alice"))
    }

    @Test
    fun optionChangeAutoRetranslateRespectsPausedAndUntranslatedStates() {
        val readyContinuous = AiTranslateSettings(
            enabled = true,
            provider = AiProviderPreset.BILIBILI_INDEX_TRANSLATE,
            continuousTranslate = true,
        )
        val readySingle = readyContinuous.copy(continuousTranslate = false)
        val unreadyApi = AiTranslateSettings(
            enabled = true,
            provider = AiProviderPreset.OPENAI,
            apiKey = "",
            continuousTranslate = true,
        )

        // 1. 持续翻译运行中：切换语言/排版/引擎应立即触发重译
        assertTrue(
            shouldAutoRetranslateOnOptionChange(
                nextSettings = readyContinuous,
                continuousSessionActive = true,
                visiblePages = listOf(10, 11),
                translatedPages = setOf(10, 11, 12),
                translatingPages = emptySet(),
            ),
        )

        // 2. 暂停持续翻译后：即使当前页仍有旧译文，切换语言也绝不能误触发翻译
        assertFalse(
            shouldAutoRetranslateOnOptionChange(
                nextSettings = readyContinuous,
                continuousSessionActive = false,
                visiblePages = listOf(10, 11),
                translatedPages = setOf(10, 11, 12),
                translatingPages = emptySet(),
            ),
        )

        // 3. 持续翻译未启动（无译文）：切换选项不触发翻译
        assertFalse(
            shouldAutoRetranslateOnOptionChange(
                nextSettings = readyContinuous,
                continuousSessionActive = false,
                visiblePages = listOf(10),
                translatedPages = emptySet(),
                translatingPages = emptySet(),
            ),
        )

        // 4. 非持续翻译模式 + 当前页已有译文或正在翻译：应重译
        assertTrue(
            shouldAutoRetranslateOnOptionChange(
                nextSettings = readySingle,
                continuousSessionActive = false,
                visiblePages = listOf(10, 11),
                translatedPages = setOf(10),
                translatingPages = emptySet(),
            ),
        )
        assertTrue(
            shouldAutoRetranslateOnOptionChange(
                nextSettings = readySingle,
                continuousSessionActive = false,
                visiblePages = listOf(10),
                translatedPages = emptySet(),
                translatingPages = setOf(10),
            ),
        )

        // 5. 非持续翻译模式 + 当前页没有译文（即便别页有译文）：绝不触发翻译
        assertFalse(
            shouldAutoRetranslateOnOptionChange(
                nextSettings = readySingle,
                continuousSessionActive = false,
                visiblePages = listOf(10),
                translatedPages = setOf(5, 12),
                translatingPages = emptySet(),
            ),
        )

        // 6. 切换到未配置 Key 的 AI API：不触发翻译
        assertFalse(
            shouldAutoRetranslateOnOptionChange(
                nextSettings = unreadyApi,
                continuousSessionActive = true,
                visiblePages = listOf(10),
                translatedPages = setOf(10),
                translatingPages = emptySet(),
            ),
        )
    }

    @Test
    fun translateCacheRemoveByPageUrlsEvictsCurrentAndSubsequentOnly() {
        AiTranslateCache.clear()
        val kPrev = AiTranslateCache.key("https://img/p1.jpg", AiTranslateMode.FULL_PAGE, null, TranslateTargetLang.ZH_CN, "m1")
        val kCurr = AiTranslateCache.key(
            pageUrl = "https://img/p2.jpg?x=a|b",
            mode = AiTranslateMode.FULL_PAGE,
            crop = null,
            targetLang = TranslateTargetLang.ZH_CN,
            model = "m1",
            provider = "bilibili_index",
            textDirection = TranslateTextDirection.AUTO,
        )
        val kCurrVert = AiTranslateCache.key(
            pageUrl = "https://img/p2.jpg?x=a|b",
            mode = AiTranslateMode.FULL_PAGE,
            crop = null,
            targetLang = TranslateTargetLang.ZH_CN,
            model = "m1",
            provider = "bilibili_index",
            textDirection = TranslateTextDirection.VERTICAL,
        )
        val kCurrOtherProvider = AiTranslateCache.key(
            pageUrl = "https://img/p2.jpg?x=a|b",
            mode = AiTranslateMode.FULL_PAGE,
            crop = null,
            targetLang = TranslateTargetLang.ZH_CN,
            model = "m1",
            provider = "openai",
            textDirection = TranslateTextDirection.AUTO,
        )
        val kNext = AiTranslateCache.key("https://img/p3.jpg", AiTranslateMode.FULL_PAGE, null, TranslateTargetLang.EN, "m1")
        val dummy = AiTranslateResult(
            items = emptyList(),
            rawText = "",
            thinking = "",
            model = "m1",
            elapsedMs = 1L,
        )
        assertTrue(kCurr != kCurrVert)
        assertTrue(kCurr != kCurrOtherProvider)
        AiTranslateCache.put(kPrev, dummy)
        AiTranslateCache.put(kCurr, dummy)
        AiTranslateCache.put(kCurrVert, dummy)
        AiTranslateCache.put(kNext, dummy)

        AiTranslateCache.removeByPageUrls(setOf("https://img/p2.jpg?x=a|b", "https://img/p3.jpg"))

        assertNotNull(AiTranslateCache.get(kPrev))
        assertNull(AiTranslateCache.get(kCurr))
        assertNull(AiTranslateCache.get(kCurrVert))
        assertNull(AiTranslateCache.get(kNext))
        AiTranslateCache.clear()
    }

    @Test
    fun doublePageContinuousPrefetchCoversFullNextSpreadInFreeAndApiModes() {
        // 免费模式 + 双页模式（无论是否开提前预译）：下一跨页的两页必须一起进入预译，不能只预译 1 页
        val freeDoublePrefetchOn = computePrefetchBudget(
            isDoubleMode = true,
            isFreeMode = true,
            prefetchNext = true,
        )
        assertEquals(listOf(103, 104), computeContinuousPrefetchPages(
            visiblePages = listOf(101, 102),
            totalPages = 188,
            translatedPages = setOf(101, 102),
            translatingPages = emptySet(),
            failedPages = emptySet(),
            minAheadBuffer = freeDoublePrefetchOn.minAheadBuffer,
            replenishBatch = freeDoublePrefetchOn.replenishBatch,
        ))

        val freeDoublePrefetchOff = computePrefetchBudget(
            isDoubleMode = true,
            isFreeMode = true,
            prefetchNext = false,
        )
        assertEquals(listOf(103, 104), computeContinuousPrefetchPages(
            visiblePages = listOf(101, 102),
            totalPages = 188,
            translatedPages = setOf(101, 102),
            translatingPages = emptySet(),
            failedPages = emptySet(),
            minAheadBuffer = freeDoublePrefetchOff.minAheadBuffer,
            replenishBatch = freeDoublePrefetchOff.replenishBatch,
        ))

        // API 模式 + 双页模式：同样完整覆盖下一跨页
        val apiDoublePrefetchOn = computePrefetchBudget(
            isDoubleMode = true,
            isFreeMode = false,
            prefetchNext = true,
        )
        assertEquals(listOf(103, 104), computeContinuousPrefetchPages(
            visiblePages = listOf(101, 102),
            totalPages = 188,
            translatedPages = setOf(101, 102),
            translatingPages = emptySet(),
            failedPages = emptySet(),
            minAheadBuffer = apiDoublePrefetchOn.minAheadBuffer,
            replenishBatch = apiDoublePrefetchOn.replenishBatch,
        ))

        // 单页免费模式未开提前预译保持 1 页轻量预译
        val freeSinglePrefetchOff = computePrefetchBudget(
            isDoubleMode = false,
            isFreeMode = true,
            prefetchNext = false,
        )
        assertEquals(listOf(11), computeContinuousPrefetchPages(
            visiblePages = listOf(10),
            totalPages = 50,
            translatedPages = setOf(10),
            translatingPages = emptySet(),
            failedPages = emptySet(),
            minAheadBuffer = freeSinglePrefetchOff.minAheadBuffer,
            replenishBatch = freeSinglePrefetchOff.replenishBatch,
        ))
    }

    @Test
    fun parseTranslationItemsFallsBackToCropRectWhenRegionBoxMissing() {
        val crop = CropRect(left = 0.20f, top = 0.30f, right = 0.50f, bottom = 0.60f)
        val raw = """{"items":[{"index":1,"kind":"dialogue","original":"テスト","translated":"测试对白"}]}"""
        val parsed = AiTranslateClient.parseTranslationItems(raw, cropRect = crop)
        assertEquals(1, parsed.size)
        val box = assertNotNull(parsed.first().box)
        assertTrue(box.left >= crop.left && box.right <= crop.right)
        assertTrue(box.top >= crop.top && box.bottom <= crop.bottom)
    }

    @Test
    fun refineItemsMultiBubbleCropDoesNotExplodeHorizontally() {
        val skia = Bitmap()
        skia.allocPixels(ImageInfo.makeN32Premul(300, 200))
        Canvas(skia).apply {
            clear(Color.WHITE)
            val ink = Paint().apply { color = Color.BLACK }
            // 模拟多气泡区域内左右分散的细碎墨迹（无封闭白泡外框）
            for (x in 20..270 step 14) {
                drawRect(SkRect.makeXYWH(x.toFloat(), 40f, 6f, 20f), ink)
                drawRect(SkRect.makeXYWH(x.toFloat(), 120f, 6f, 20f), ink)
            }
        }
        val composeBmp = skia.asComposeImageBitmap()
        val items = listOf(
            AiTranslateItem(
                index = 1,
                kind = "dialogue",
                original = "A",
                translated = "气泡一",
                box = TextBoxRect(left = 0.10f, top = 0.15f, right = 0.30f, bottom = 0.35f),
            ),
            AiTranslateItem(
                index = 2,
                kind = "dialogue",
                original = "B",
                translated = "气泡二",
                box = TextBoxRect(left = 0.65f, top = 0.55f, right = 0.85f, bottom = 0.75f),
            ),
        )
        val refined = AiTranslateClient.refineItemsWithBitmap(
            items = items,
            bitmap = composeBmp,
            cropBounds = CropRect(left = 0.02f, top = 0.02f, right = 0.98f, bottom = 0.98f),
        )
        assertEquals(2, refined.size)
        val b1 = assertNotNull(refined[0].box)
        val b2 = assertNotNull(refined[1].box)
        assertTrue(b1.width <= 0.32f, "多气泡不应水平炸成横条，实际 width=${b1.width}")
        assertTrue(b2.width <= 0.32f, "多气泡不应水平炸成横条，实际 width=${b2.width}")
    }

    @Test
    fun freeModeIsolatesSavedPaidApiKeyAndRestrictsOutboundAuthOrigin() {
        val paidKey = listOf("fixture", "paid", "secret", "001").joinToString("-")
        val freeSettings = AiTranslateSettings(
            provider = AiProviderPreset.BILIBILI_INDEX_TRANSLATE,
            baseUrl = "http://127.0.0.1:18080/v1",
            apiKey = paidKey,
            model = "Index-Translate",
        )
        assertEquals(AiProviderPreset.BILIBILI_INDEX_TRANSLATE.defaultApiKey, freeSettings.effectiveApiKey)
        assertFalse(freeSettings.effectiveApiKey.contains(paidKey))
        assertEquals(AiProviderPreset.BILIBILI_INDEX_TRANSLATE.baseUrl, freeSettings.authorizedAuthOrigin)

        val freeHeaders = AiTranslateClient.buildOutboundHeaders(
            settings = freeSettings,
            targetUrl = "http://127.0.0.1:18080/v1/chat/completions",
            extraHeaders = mapOf("Content-Type" to "application/json"),
        )
        assertNull(freeHeaders["Authorization"])
        assertFalse(freeHeaders.values.any { it.contains(paidKey) })

        val paidSettings = freeSettings.copy(
            provider = AiProviderPreset.OPENAI,
            baseUrl = "https://api.openai.com/v1",
            model = "gpt-4o-mini",
        )
        assertEquals(paidKey, paidSettings.effectiveApiKey)
        assertEquals("https://api.openai.com/v1", paidSettings.authorizedAuthOrigin)

        val sameOriginHeaders = AiTranslateClient.buildOutboundHeaders(
            settings = paidSettings,
            targetUrl = "https://api.openai.com/v1/chat/completions",
        )
        assertEquals("Bearer $paidKey", sameOriginHeaders["Authorization"])

        val crossOriginHeaders = AiTranslateClient.buildOutboundHeaders(
            settings = paidSettings,
            targetUrl = "https://mirror.example.com/v1/chat/completions",
        )
        assertNull(crossOriginHeaders["Authorization"])

        val switchedFree = paidSettings.switchMode(useFree = true)
        assertEquals(AiProviderPreset.BILIBILI_INDEX_TRANSLATE, switchedFree.provider)
        assertEquals(AiProviderPreset.BILIBILI_INDEX_TRANSLATE.defaultApiKey, switchedFree.effectiveApiKey)
        assertEquals(paidKey, switchedFree.apiKey, "切到免费模式时应保留内存中的付费密钥供切回恢复")
        val switchedBack = switchedFree.switchMode(useFree = false)
        assertEquals(paidKey, switchedBack.effectiveApiKey)
    }

    @Test
    fun freeModeLiveRequestNeverLeaksPaidKeyAndCrossOriginRedirectStripsAuth() = kotlinx.coroutines.runBlocking {
        val paidKey = listOf("fixture", "paid", "secret", "002").joinToString("-")
        val primary = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val otherOrigin = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val primaryAuths = java.util.concurrent.CopyOnWriteArrayList<String>()
        val otherAuths = java.util.concurrent.CopyOnWriteArrayList<String>()
        val okPayload = """{"choices":[{"message":{"content":"OK"}}]}""".toByteArray(Charsets.UTF_8)

        otherOrigin.createContext("/v1/chat/completions") { exchange ->
            otherAuths.add(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, okPayload.size.toLong())
            exchange.responseBody.use { it.write(okPayload) }
            exchange.close()
        }
        otherOrigin.start()

        val otherPort = otherOrigin.address.port
        primary.createContext("/free/v1/models") { exchange ->
            primaryAuths.add(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            val modelsBody = """{"data":[{"id":"Index-Translate"}]}""".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, modelsBody.size.toLong())
            exchange.responseBody.use { it.write(modelsBody) }
            exchange.close()
        }
        primary.createContext("/free/v1/chat/completions") { exchange ->
            primaryAuths.add(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, okPayload.size.toLong())
            exchange.responseBody.use { it.write(okPayload) }
            exchange.close()
        }
        primary.createContext("/redirect/v1/chat/completions") { exchange ->
            primaryAuths.add(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            exchange.responseHeaders.add("Location", "http://127.0.0.1:$otherPort/v1/chat/completions")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        primary.start()

        try {
            val primaryPort = primary.address.port
            val freeSettings = AiTranslateSettings(
                provider = AiProviderPreset.BILIBILI_INDEX_TRANSLATE,
                baseUrl = "http://127.0.0.1:$primaryPort/free/v1",
                apiKey = paidKey,
                model = "Index-Translate",
            )
            val freeRes = AiTranslateClient.testConnection(freeSettings)
            assertTrue(freeRes.ok, "免费模式本地探活应成功: ${freeRes.message}")
            val modelsRes = AiTranslateClient.fetchModels(freeSettings)
            assertTrue(modelsRes.isSuccess, "免费模式拉取模型列表应成功")
            assertEquals(listOf("", ""), primaryAuths, "免费模式所有出站接口绝不得携带保存的付费密钥")

            primaryAuths.clear()
            val paidRes = AiTranslateClient.testConnection(
                AiTranslateSettings(
                    provider = AiProviderPreset.CUSTOM,
                    baseUrl = "http://127.0.0.1:$primaryPort/redirect/v1",
                    apiKey = paidKey,
                    model = "test-model",
                )
            )
            assertTrue(paidRes.ok, "跨源重定向后应能拿到目标响应: ${paidRes.message}")
            assertEquals(listOf("Bearer $paidKey"), primaryAuths, "同源首跳应携带授权头")
            assertEquals(listOf(""), otherAuths, "跨源重定向目标不得收到授权头")
        } finally {
            primary.stop(0)
            otherOrigin.stop(0)
        }
    }
}
