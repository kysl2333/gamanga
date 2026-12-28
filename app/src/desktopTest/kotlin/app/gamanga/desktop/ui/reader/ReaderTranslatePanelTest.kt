package app.gamanga.desktop.ui.reader

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.core.translate.AiTranslateItem
import app.gamanga.desktop.core.translate.AiTranslateResult
import app.gamanga.desktop.core.translate.AiTranslateSettings
import app.gamanga.desktop.core.upscale.UpscaleModelId
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.ui.theme.AppTheme
import app.gamanga.desktop.ui.theme.GamangaPalettes
import kotlin.test.assertFalse
import app.gamanga.desktop.ui.theme.LocalGamangaColors
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReaderTranslatePanelTest {
    @get:Rule val rule = createComposeRule()

    private fun readySettings() = AiTranslateSettings(enabled = true).switchMode(true)

    private fun sampleSlot(pageIndex: Int, pageNumber: Int, side: String? = null) = PageTranslateSlot(
        pageIndex = pageIndex,
        pageNumber = pageNumber,
        sideLabel = side,
        result = AiTranslateResult(
            items = listOf(
                AiTranslateItem(
                    index = 1,
                    kind = "dialogue",
                    original = "こんにちは",
                    translated = "你好，第${pageNumber}页",
                ),
            ),
            rawText = "",
            elapsedMs = 820L,
            model = "bili-free",
        ),
    )

    @Test
    fun `dynamic island starts compact and switches popovers mutually exclusively`() {
        var selectedUpscale: UpscaleModelId? = null
        var upscaleEnabled by mutableStateOf(false)

        rule.setContent {
            AppTheme {
                Box(Modifier.requiredSize(1000.dp, 700.dp), contentAlignment = Alignment.TopCenter) {
                    ReaderTranslatePanel(
                        settings = readySettings(),
                        pageSlots = listOf(
                            sampleSlot(0, 1, "右"),
                            sampleSlot(1, 2, "左"),
                        ),
                        pageCount = 24,
                        readerMode = ReaderMode.DOUBLE,
                        isDoublePage = true,
                        readingOrderRtl = true,
                        continuousActive = false,
                        regionSelecting = false,
                        overlayOnPage = true,
                        upscaleEnabled = upscaleEnabled,
                        upscaleModel = selectedUpscale ?: UpscaleModelId.ARTCNN_C4F32_2X,
                        onSelectUpscale = { chosen ->
                            selectedUpscale = chosen
                            upscaleEnabled = chosen != null
                        },
                        onMinimize = {},
                        onToggleOverlayOnPage = {},
                        onSwitchTranslateMode = {},
                        onChangeReasoningEffort = {},
                        onChangeTargetLang = {},
                        onToggleContinuous = {},
                        onTogglePrefetchNext = {},
                        onDrag = {},
                        onTranslateFullPage = {},
                        onPauseContinuous = {},
                        onTranslateSingleSlot = { _, _ -> },
                        onStartRegionSelect = {},
                        onCancel = {},
                        onClose = {},
                    )
                }
            }
        }
        rule.waitForIdle()

        val initialHeight = rule.onNodeWithTag("reader-translate-panel").fetchSemanticsNode().boundsInRoot.height
        val maxCompactPx = with(rule.density) { 56.dp.toPx() }
        assertTrue(initialHeight <= maxCompactPx, "默认灵动条应保持紧凑单行高度：height=$initialHeight")
        rule.onAllNodesWithTag("reader-translate-popover-upscale-card").assertCountEquals(0)
        rule.onAllNodesWithTag("reader-translate-popover-params-card").assertCountEquals(0)
        rule.onAllNodesWithTag("reader-translate-popover-items-card").assertCountEquals(0)

        rule.onNodeWithTag("reader-translate-popover-upscale").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("reader-translate-popover-upscale-card").assertExists()
        rule.onNodeWithText("轻量").assertExists()
        rule.onNodeWithText("高精度").assertExists()
        rule.onNodeWithText("轻量").performClick()
        rule.waitForIdle()
        assertEquals(UpscaleModelId.ARTCNN_C4F32_2X, selectedUpscale)

        rule.onNodeWithTag("reader-translate-popover-params").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithTag("reader-translate-popover-upscale-card").assertCountEquals(0)
        rule.onNodeWithTag("reader-translate-popover-params-card").assertExists()
        rule.onNodeWithText("持续翻译").assertExists()

        rule.onNodeWithTag("reader-translate-popover-items").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithTag("reader-translate-popover-params-card").assertCountEquals(0)
        rule.onNodeWithTag("reader-translate-popover-items-card").assertExists()
        rule.onNodeWithText("双页同览").assertExists()
        rule.onNodeWithText("你好，第1页").assertExists()
    }

    @Test
    fun `dynamic island supports dragging and minimizing to floating ball`() {
        var minimized by mutableStateOf(false)

        rule.setContent {
            AppTheme {
                Box(Modifier.requiredSize(1000.dp, 700.dp)) {
                    ReaderTranslateHost(
                        settings = readySettings(),
                        pageSlots = listOf(sampleSlot(0, 1)),
                        pageCount = 10,
                        readerMode = ReaderMode.SINGLE,
                        isDoublePage = false,
                        readingOrderRtl = false,
                        minimized = minimized,
                        continuousActive = false,
                        regionSelecting = false,
                        overlayOnPage = true,
                        onToggleMinimized = { minimized = !minimized },
                        onToggleOverlayOnPage = {},
                        onSwitchTranslateMode = {},
                        onChangeReasoningEffort = {},
                        onChangeTargetLang = {},
                        onToggleContinuous = {},
                        onTogglePrefetchNext = {},
                        viewportSize = IntSize(1000, 700),
                        onTranslateFullPage = {},
                        onPauseContinuous = {},
                        onTranslateSingleSlot = { _, _ -> },
                        onStartRegionSelect = {},
                        onCancel = {},
                        onClose = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        rule.waitForIdle()

        val beforeBounds = rule.onNodeWithTag("reader-translate-panel").fetchSemanticsNode().boundsInRoot
        rule.onNodeWithTag("reader-translate-drag-handle").performMouseInput {
            moveTo(center)
            press()
            moveBy(Offset(80f, 60f))
            release()
        }
        rule.waitForIdle()
        val afterBounds = rule.onNodeWithTag("reader-translate-panel").fetchSemanticsNode().boundsInRoot
        assertTrue(afterBounds.left > beforeBounds.left + 40f, "拖拽把手应带动灵动条水平位移：$beforeBounds -> $afterBounds")
        assertTrue(afterBounds.top > beforeBounds.top + 30f, "拖拽把手应带动灵动条垂直位移：$beforeBounds -> $afterBounds")

        rule.onNodeWithTag("reader-translate-minimize-btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("reader-translate-ball").assertExists()
    }

    @Test
    fun `option box is strictly lighter than popover surface across all five themes`() {
        val palettes = listOf(
            "SkyBlueLight" to GamangaPalettes.SkyBlueLight,
            "SakuraPinkLight" to GamangaPalettes.SakuraPinkLight,
            "MintGreenLight" to GamangaPalettes.MintGreenLight,
            "PureWhiteLight" to GamangaPalettes.PureWhiteLight,
            "DarkStandard" to GamangaPalettes.DarkStandard,
        )
        val results = linkedMapOf<String, Pair<Float, Float>>()

        rule.setContent {
            palettes.forEach { (name, palette) ->
                CompositionLocalProvider(LocalGamangaColors provides palette) {
                    results[name] = aiPopoverSurfaceColor().luminance() to aiOptionBoxColor().luminance()
                }
            }
        }
        rule.waitForIdle()

        palettes.forEach { (name, _) ->
            val (surfaceLum, optionLum) = results.getValue(name)
            assertTrue(
                optionLum > surfaceLum,
                "主题 $name 下选项框应浅于子卡背景：optionLum=$optionLum, surfaceLum=$surfaceLum",
            )
        }
    }

    @Test
    fun `popover flips above capsule near bottom edge and dismisses on scrim click`() {
        var dragOffset by mutableStateOf(Offset(0f, 520f))
        var activePopover by mutableStateOf<AiIslandPopover?>(null)

        rule.setContent {
            AppTheme {
                Box(Modifier.requiredSize(1000.dp, 700.dp)) {
                    ReaderTranslateHost(
                        settings = readySettings(),
                        pageSlots = listOf(sampleSlot(0, 1)),
                        pageCount = 10,
                        readerMode = ReaderMode.SINGLE,
                        isDoublePage = false,
                        readingOrderRtl = false,
                        minimized = false,
                        continuousActive = false,
                        regionSelecting = false,
                        overlayOnPage = true,
                        onToggleMinimized = {},
                        onToggleOverlayOnPage = {},
                        onSwitchTranslateMode = {},
                        onChangeReasoningEffort = {},
                        onChangeTargetLang = {},
                        onToggleContinuous = {},
                        onTogglePrefetchNext = {},
                        viewportSize = IntSize(1000, 700),
                        onTranslateFullPage = {},
                        onPauseContinuous = {},
                        onTranslateSingleSlot = { _, _ -> },
                        onStartRegionSelect = {},
                        onCancel = {},
                        onClose = {},
                        expandedDragOffset = dragOffset,
                        onExpandedDragOffsetChange = { dragOffset = it },
                        activePopover = activePopover,
                        onActivePopoverChange = { activePopover = it },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithTag("reader-translate-popover-upscale").performClick()
        rule.waitForIdle()

        val cardBounds = rule.onNodeWithTag("reader-translate-popover-upscale-card").fetchSemanticsNode().boundsInRoot
        val handleBounds = rule.onNodeWithTag("reader-translate-drag-handle").fetchSemanticsNode().boundsInRoot
        val viewportHeightPx = with(rule.density) { 700.dp.toPx() }
        assertTrue(cardBounds.top >= 0f && cardBounds.bottom <= viewportHeightPx, "底部展开子卡不得超出视口：$cardBounds")
        assertTrue(cardBounds.bottom <= handleBounds.top, "底部展开子卡应向上翻转到胶囊上方：card=$cardBounds, handle=$handleBounds")

        rule.onNodeWithTag("reader-translate-popover-scrim").performMouseInput {
            click(Offset(20f, 20f))
        }
        rule.waitForIdle()
        rule.onAllNodesWithTag("reader-translate-popover-upscale-card").assertCountEquals(0)
    }

    @Test
    fun `dragging across flip threshold with popover open preserves gesture and flips smoothly`() {
        var dragOffset by mutableStateOf(Offset(0f, 480f))
        var activePopover by mutableStateOf<AiIslandPopover?>(AiIslandPopover.UPSCALE)

        rule.setContent {
            AppTheme {
                Box(Modifier.requiredSize(1000.dp, 700.dp)) {
                    ReaderTranslateHost(
                        settings = readySettings(),
                        pageSlots = listOf(sampleSlot(0, 1)),
                        pageCount = 10,
                        readerMode = ReaderMode.SINGLE,
                        isDoublePage = false,
                        readingOrderRtl = false,
                        minimized = false,
                        continuousActive = false,
                        regionSelecting = false,
                        overlayOnPage = true,
                        onToggleMinimized = {},
                        onToggleOverlayOnPage = {},
                        onSwitchTranslateMode = {},
                        onChangeReasoningEffort = {},
                        onChangeTargetLang = {},
                        onToggleContinuous = {},
                        onTogglePrefetchNext = {},
                        viewportSize = IntSize(1000, 700),
                        onTranslateFullPage = {},
                        onPauseContinuous = {},
                        onTranslateSingleSlot = { _, _ -> },
                        onStartRegionSelect = {},
                        onCancel = {},
                        onClose = {},
                        expandedDragOffset = dragOffset,
                        onExpandedDragOffsetChange = { dragOffset = it },
                        activePopover = activePopover,
                        onActivePopoverChange = { activePopover = it },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        rule.waitForIdle()

        val initialCard = rule.onNodeWithTag("reader-translate-popover-upscale-card").fetchSemanticsNode().boundsInRoot
        val initialHandle = rule.onNodeWithTag("reader-translate-drag-handle").fetchSemanticsNode().boundsInRoot
        assertTrue(initialCard.bottom <= initialHandle.top, "初始底边位置子卡应在胶囊上方")

        rule.onNodeWithTag("reader-translate-drag-handle").performMouseInput {
            moveTo(center)
            press()
            moveBy(Offset(0f, -200f))
            moveBy(Offset(0f, -180f))
            release()
        }
        rule.waitForIdle()

        rule.onNodeWithTag("reader-translate-popover-upscale-card").assertExists()
        val afterCard = rule.onNodeWithTag("reader-translate-popover-upscale-card").fetchSemanticsNode().boundsInRoot
        val afterHandle = rule.onNodeWithTag("reader-translate-drag-handle").fetchSemanticsNode().boundsInRoot
        assertTrue(afterHandle.top < initialHandle.top - 250f, "跨翻转阈值持续拖拽不应中断：$initialHandle -> $afterHandle")
        assertTrue(afterCard.top >= afterHandle.bottom, "拖回顶部后子卡应翻回胶囊下方：card=$afterCard, handle=$afterHandle")
    }

    @Test
    fun `timeout prompt auto opens items popover`() {
        rule.setContent {
            AppTheme {
                Box(Modifier.requiredSize(1000.dp, 700.dp)) {
                    ReaderTranslateHost(
                        settings = readySettings(),
                        pageSlots = listOf(
                            PageTranslateSlot(
                                pageIndex = 0,
                                pageNumber = 1,
                                loading = true,
                                timedOutPrompt = true,
                            ),
                        ),
                        pageCount = 10,
                        readerMode = ReaderMode.SINGLE,
                        isDoublePage = false,
                        readingOrderRtl = false,
                        minimized = false,
                        continuousActive = false,
                        regionSelecting = false,
                        overlayOnPage = true,
                        onToggleMinimized = {},
                        onToggleOverlayOnPage = {},
                        onSwitchTranslateMode = {},
                        onChangeReasoningEffort = {},
                        onChangeTargetLang = {},
                        onToggleContinuous = {},
                        onTogglePrefetchNext = {},
                        viewportSize = IntSize(1000, 700),
                        onTranslateFullPage = {},
                        onPauseContinuous = {},
                        onTranslateSingleSlot = { _, _ -> },
                        onStartRegionSelect = {},
                        onCancel = {},
                        onClose = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithTag("reader-translate-popover-items-card").assertExists()
        rule.onNodeWithText("重试").assertExists()
    }

    @Test
    fun resolveAiPopoverOpenAboveRespectsSpaceAndHysteresis() {
        // 靠下位置：下方空间不足且上方空间更大 -> 向上展开
        assertTrue(
            resolveAiPopoverOpenAbove(
                spaceAbovePx = 500f,
                spaceBelowPx = 120f,
                estimatedPopoverPx = 220f,
                popoverGapPx = 8f,
                currentlyAbove = false,
                hysteresisPx = 24f,
            ),
        )
        // 靠上位置：下方空间充足 -> 向下展开
        assertFalse(
            resolveAiPopoverOpenAbove(
                spaceAbovePx = 80f,
                spaceBelowPx = 500f,
                estimatedPopoverPx = 220f,
                popoverGapPx = 8f,
                currentlyAbove = false,
                hysteresisPx = 24f,
            ),
        )
        // 边界滞回：已向上展开且位于临界区附近时不立刻翻回下方
        assertTrue(
            resolveAiPopoverOpenAbove(
                spaceAbovePx = 300f,
                spaceBelowPx = 230f,
                estimatedPopoverPx = 220f,
                popoverGapPx = 8f,
                currentlyAbove = true,
                hysteresisPx = 24f,
            ),
        )
    }

    @Test
    fun `page bubble overlay preserves cached inpaint patches across incremental updates`() {
        val patchDir = java.nio.file.Files.createTempDirectory("gamanga-patch-test-").toFile()
        val patchFile = java.io.File(patchDir, "patch1.png")
        org.jetbrains.skia.Surface.makeRasterN32Premul(16, 16).use { surface ->
            surface.canvas.clear(0xFFE0E0E0.toInt())
            surface.makeImageSnapshot().use { snap ->
                snap.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { patchFile.writeBytes(it.bytes) }
            }
        }
        try {
            InpaintPatchBitmapCache.clear()
            var items by mutableStateOf(
                listOf(
                    AiTranslateItem(
                        index = 1,
                        kind = "dialogue",
                        original = "おい",
                        translated = "喂",
                        box = app.gamanga.desktop.core.translate.TextBoxRect(0.1f, 0.1f, 0.4f, 0.3f),
                        inpaintPatchPath = patchFile.absolutePath,
                    ),
                ),
            )
            rule.setContent {
                AppTheme {
                    Box(Modifier.requiredSize(400.dp, 600.dp)) {
                        PageBubbleOverlay(
                            items = items,
                            textDirection = app.gamanga.desktop.core.translate.TranslateTextDirection.HORIZONTAL,
                            pageKey = "page-1",
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
            rule.waitForIdle()
            val deadline = System.currentTimeMillis() + 2_000L
            while (InpaintPatchBitmapCache.get(patchFile.absolutePath) == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L)
                rule.waitForIdle()
            }
            val firstBmp = InpaintPatchBitmapCache.get(patchFile.absolutePath)
            assertNotNull(firstBmp, "首个补丁解码后应写入内存 LRU 缓存")

            items = items + AiTranslateItem(
                index = 2,
                kind = "dialogue",
                original = "待って",
                translated = "等一下",
                box = app.gamanga.desktop.core.translate.TextBoxRect(0.5f, 0.4f, 0.8f, 0.6f),
            )
            rule.waitForIdle()
            assertEquals(firstBmp, InpaintPatchBitmapCache.get(patchFile.absolutePath))
            // LaMa 补丁气泡同时绘制描边层与正文层，语义树存在 2 个同名 Text 节点属预期行为。
            rule.onAllNodesWithText("喂").assertCountEquals(2)
            assertTrue(rule.onAllNodesWithText("等一下").fetchSemanticsNodes().isNotEmpty())
        } finally {
            InpaintPatchBitmapCache.clear()
            patchDir.deleteRecursively()
        }
    }

    @Test
    fun `free model order is 2B 9B 35B with vision help tip and guided view drops experimental badge`() {
        rule.setContent {
            AppTheme {
                Box(Modifier.requiredSize(1000.dp, 700.dp), contentAlignment = Alignment.TopCenter) {
                    ReaderTranslatePanel(
                        settings = readySettings(),
                        pageSlots = listOf(sampleSlot(0, 1)),
                        pageCount = 10,
                        readerMode = ReaderMode.SINGLE,
                        isDoublePage = false,
                        readingOrderRtl = true,
                        continuousActive = false,
                        regionSelecting = false,
                        overlayOnPage = true,
                        onMinimize = {},
                        onToggleOverlayOnPage = {},
                        onSwitchTranslateMode = {},
                        onChangeReasoningEffort = {},
                        onChangeTargetLang = {},
                        onToggleContinuous = {},
                        onTogglePrefetchNext = {},
                        onDrag = {},
                        onTranslateFullPage = {},
                        onPauseContinuous = {},
                        onTranslateSingleSlot = { _, _ -> },
                        onStartRegionSelect = {},
                        onCancel = {},
                        onClose = {},
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithTag("reader-translate-popover-params").performClick()
        rule.waitForIdle()
        val b2 = rule.onNodeWithText("2B（极速）").fetchSemanticsNode().boundsInRoot
        val b9 = rule.onNodeWithText("9B").fetchSemanticsNode().boundsInRoot
        val b35 = rule.onNodeWithText("35B").fetchSemanticsNode().boundsInRoot
        assertTrue(b2.left < b9.left && b9.left < b35.left, "免费模型顺序应为 2B -> 9B -> 35B：$b2 / $b9 / $b35")
        rule.onAllNodesWithText("35B（视觉）").assertCountEquals(0)
        val help = rule.onNodeWithTag("reader-bilibili-vision-help").fetchSemanticsNode().boundsInRoot
        assertTrue(help.left >= b35.right - 2f, "问号提示应紧跟在 35B 右侧：35B=$b35, help=$help")
        rule.onNodeWithTag("reader-bilibili-vision-help").performClick()
        rule.waitForIdle()
        rule.onNodeWithText(
            app.gamanga.desktop.core.translate.AiProviderPreset.BILIBILI_VISION_MODEL_HELP,
        ).assertExists()

        rule.onNodeWithTag("reader-translate-popover-guided").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("实验性").assertCountEquals(0)
        rule.onAllNodesWithText("试验性").assertCountEquals(0)
    }

    @Test
    fun `glossary dialog opens from params popover and saves encoded entries`() {
        var savedRules = ""
        var savedInVision = false

        rule.setContent {
            AppTheme {
                Box(Modifier.requiredSize(1000.dp, 700.dp), contentAlignment = Alignment.TopCenter) {
                    ReaderTranslatePanel(
                        settings = readySettings(),
                        pageSlots = listOf(sampleSlot(0, 1)),
                        pageCount = 10,
                        readerMode = ReaderMode.SINGLE,
                        isDoublePage = false,
                        readingOrderRtl = true,
                        continuousActive = false,
                        regionSelecting = false,
                        overlayOnPage = true,
                        onMinimize = {},
                        onToggleOverlayOnPage = {},
                        onSwitchTranslateMode = {},
                        onChangeReasoningEffort = {},
                        onChangeTargetLang = {},
                        onToggleContinuous = {},
                        onTogglePrefetchNext = {},
                        onSaveGlossary = { rules, inVision ->
                            savedRules = rules
                            savedInVision = inVision
                        },
                        onDrag = {},
                        onTranslateFullPage = {},
                        onPauseContinuous = {},
                        onTranslateSingleSlot = { _, _ -> },
                        onStartRegionSelect = {},
                        onCancel = {},
                        onClose = {},
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithTag("reader-translate-popover-params").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("reader-translate-glossary-btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("reader-glossary-dialog").assertExists()
        rule.onNodeWithTag("reader-glossary-source-input").performTextInput("領域展開")
        rule.onNodeWithTag("reader-glossary-target-input").performTextInput("领域展开")
        rule.onNodeWithTag("reader-glossary-add-btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("reader-glossary-save-btn").performClick()
        rule.waitForIdle()

        assertEquals(
            listOf(app.gamanga.desktop.core.translate.AiGlossaryEntry("領域展開", "领域展开", true)),
            app.gamanga.desktop.core.translate.AiTranslateRules.parseGlossaryEntries(savedRules),
        )
        assertFalse(savedInVision)
    }

    @Test
    fun `glossary dialog edits existing entry in place preserving order`() {
        var savedRules = ""
        val initialRules = app.gamanga.desktop.core.translate.AiTranslateRules.encodeGlossaryEntries(
            listOf(
                app.gamanga.desktop.core.translate.AiGlossaryEntry("touka", "藤花", true),
                app.gamanga.desktop.core.translate.AiGlossaryEntry("maya", "麻耶", false),
            ),
        )

        rule.setContent {
            AppTheme {
                Box(Modifier.requiredSize(1000.dp, 700.dp), contentAlignment = Alignment.TopCenter) {
                    ReaderGlossaryDialog(
                        initialRules = initialRules,
                        initialGlossaryInVision = false,
                        onSave = { rules, _ -> savedRules = rules },
                        onDismiss = {},
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onAllNodesWithTag("reader-glossary-edit-btn")[1].performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("reader-glossary-cancel-edit-btn").assertExists()
        rule.onNodeWithTag("reader-glossary-source-input").performTextReplacement("maya-chan")
        rule.onNodeWithTag("reader-glossary-target-input").performTextReplacement("麻耶酱")
        rule.onNodeWithTag("reader-glossary-add-btn").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("reader-glossary-save-btn").performClick()
        rule.waitForIdle()

        assertEquals(
            listOf(
                app.gamanga.desktop.core.translate.AiGlossaryEntry("touka", "藤花", true),
                app.gamanga.desktop.core.translate.AiGlossaryEntry("maya-chan", "麻耶酱", false),
            ),
            app.gamanga.desktop.core.translate.AiTranslateRules.parseGlossaryEntries(savedRules),
        )
    }
}
