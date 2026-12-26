package app.gamanga.desktop.ui.reader

import app.gamanga.desktop.data.backup.SettingsConfigCodec
import app.gamanga.desktop.model.CropRect
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.source.MediaAccess
import app.gamanga.desktop.source.PageImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GuidedViewControllerTest {

    private fun renderPng(width: Int, height: Int, bg: Color, rects: List<IntArray>, fg: Color): ByteArray {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = bg
        g.fillRect(0, 0, width, height)
        g.color = fg
        for (r in rects) {
            g.fillRect(r[0], r[1], r[2], r[3])
        }
        g.dispose()
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return out.toByteArray()
    }

    @Test
    fun topologicalSortHandlesTallRightPanelInRtlAndLtr() {
        val tallRight = GuidedPanel(0.55f, 0.05f, 0.40f, 0.90f)
        val topLeft = GuidedPanel(0.05f, 0.05f, 0.40f, 0.40f)
        val bottomLeft = GuidedPanel(0.05f, 0.55f, 0.40f, 0.40f)

        val rtl = sortPanelsReadingOrder(listOf(bottomLeft, topLeft, tallRight), rtl = true)
        assertEquals(listOf(tallRight, topLeft, bottomLeft), rtl)

        val ltr = sortPanelsReadingOrder(listOf(bottomLeft, tallRight, topLeft), rtl = false)
        assertEquals(listOf(topLeft, bottomLeft, tallRight), ltr)
    }

    @Test
    fun kotlinFallbackDetectsFourPanelsOnLightAndDarkGutters() {
        val boxes = listOf(
            intArrayOf(20, 20, 170, 250),
            intArrayOf(210, 20, 170, 250),
            intArrayOf(20, 310, 170, 250),
            intArrayOf(210, 310, 170, 250),
        )
        val lightPng = renderPng(400, 600, Color.WHITE, boxes, Color(35, 35, 35))
        val rtlPanels = detectPanelsKotlinFallback(lightPng, rtl = true)
        assertEquals(4, rtlPanels.size)
        assertTrue(rtlPanels[0].centerX > rtlPanels[1].centerX)
        assertTrue(rtlPanels[0].centerY < rtlPanels[2].centerY)

        val darkPng = renderPng(400, 600, Color(10, 10, 10), boxes, Color(210, 210, 210))
        val ltrPanels = detectPanelsKotlinFallback(darkPng, rtl = false)
        assertEquals(4, ltrPanels.size)
        assertTrue(ltrPanels[0].centerX < ltrPanels[1].centerX)
    }

    @Test
    fun kotlinFallbackReturnsFullPageForSplash() {
        val splashPng = renderPng(400, 600, Color(120, 120, 120), emptyList(), Color.BLACK)
        val panels = detectPanelsKotlinFallback(splashPng, rtl = true)
        assertEquals(1, panels.size)
        assertTrue(panels.first().isFullPage())
    }

    @Test
    fun computePanelFocusTransformCentersAndClamps() {
        val topRight = GuidedPanel(0.55f, 0.05f, 0.40f, 0.40f)
        val transform = computePanelFocusTransform(
            panel = topRight,
            basePageWidthPx = 700f,
            basePageHeightPx = 1000f,
            viewportWidthPx = 1280f,
            viewportHeightPx = 1000f,
        )
        assertTrue(transform.zoom > 1.5f)
        assertTrue(transform.panX < 0f)
        assertTrue(transform.panY > 0f)

        val full = computePanelFocusTransform(
            panel = GuidedPanel.FULL_PAGE,
            basePageWidthPx = 700f,
            basePageHeightPx = 1000f,
            viewportWidthPx = 1280f,
            viewportHeightPx = 1000f,
        )
        assertEquals(1f, full.zoom)
        assertEquals(0f, full.panX)
        assertEquals(0f, full.panY)
    }

    @Test
    fun stepGuidedPanelTransitionsAcrossPages() {
        assertEquals(GuidedStepResult.StayOnPage(1), stepGuidedPanel(0, 3, forward = true))
        assertEquals(GuidedStepResult.TurnPage(forward = true), stepGuidedPanel(2, 3, forward = true))
        assertEquals(GuidedStepResult.StayOnPage(1), stepGuidedPanel(2, 3, forward = false))
        assertEquals(GuidedStepResult.TurnPage(forward = false), stepGuidedPanel(0, 3, forward = false))
        assertIs<GuidedStepResult.TurnPage>(stepGuidedPanel(0, 1, forward = true))
    }

    @Test
    fun guidedViewPrefIsExportableInSettingsCodec() {
        assertTrue(SettingsConfigCodec.isExportablePref(ReaderSettings.KEY_GUIDED_VIEW, "1"))
    }

    @Test
    fun transformGuidedPanelToDisplayAccountsForCropAndRotation() {
        val panel = GuidedPanel(x = 0.2f, y = 0.2f, w = 0.3f, h = 0.3f)
        val cropped = transformGuidedPanelToDisplay(
            panel = panel,
            crop = CropRect(left = 0.1f, top = 0.1f, right = 0.9f, bottom = 0.9f),
            rotationDegrees = 0,
        )
        assertNotNull(cropped)
        assertEquals(0.125f, cropped.x, 1e-3f)
        assertEquals(0.125f, cropped.y, 1e-3f)
        assertEquals(0.375f, cropped.w, 1e-3f)
        assertEquals(0.375f, cropped.h, 1e-3f)

        val rotated90 = transformGuidedPanelToDisplay(
            panel = GuidedPanel(x = 0.0f, y = 0.0f, w = 0.4f, h = 0.2f),
            crop = CropRect.FULL,
            rotationDegrees = 90,
        )
        assertNotNull(rotated90)
        assertEquals(0.8f, rotated90.x, 1e-3f)
        assertEquals(0.0f, rotated90.y, 1e-3f)
        assertEquals(0.2f, rotated90.w, 1e-3f)
        assertEquals(0.4f, rotated90.h, 1e-3f)

        val outside = transformGuidedPanelToDisplay(
            panel = GuidedPanel(x = 0.0f, y = 0.0f, w = 0.05f, h = 0.05f),
            crop = CropRect(left = 0.2f, top = 0.2f, right = 0.9f, bottom = 0.9f),
            rotationDegrees = 0,
        )
        assertNull(outside)
    }

    @Test
    fun computePanelFocusTransformAppliesManualZoomMultiplier() {
        val panel = GuidedPanel(0.55f, 0.05f, 0.40f, 0.40f)
        val base = computePanelFocusTransform(
            panel = panel,
            basePageWidthPx = 700f,
            basePageHeightPx = 1000f,
            viewportWidthPx = 1280f,
            viewportHeightPx = 1000f,
            zoomMultiplier = 1.0f,
        )
        val zoomedIn = computePanelFocusTransform(
            panel = panel,
            basePageWidthPx = 700f,
            basePageHeightPx = 1000f,
            viewportWidthPx = 1280f,
            viewportHeightPx = 1000f,
            zoomMultiplier = 1.5f,
        )
        assertTrue(zoomedIn.zoom > base.zoom)

        val fullZoomed = computePanelFocusTransform(
            panel = GuidedPanel.FULL_PAGE,
            basePageWidthPx = 700f,
            basePageHeightPx = 1000f,
            viewportWidthPx = 1280f,
            viewportHeightPx = 1000f,
            zoomMultiplier = 1.6f,
        )
        assertEquals(1.6f, fullZoomed.zoom, 1e-3f)
    }

    @Test
    fun kotlinFallbackDecodesGrgbRawRgbaFrames() {
        val w = 200
        val h = 300
        val buf = ByteBuffer.allocate(16 + w * h * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('G'.code.toByte()).put('R'.code.toByte()).put('G'.code.toByte()).put('B'.code.toByte())
        buf.putInt(w)
        buf.putInt(h)
        buf.putInt(1)
        val boxes = listOf(
            intArrayOf(10, 10, 80, 125),
            intArrayOf(110, 10, 80, 125),
            intArrayOf(10, 160, 80, 125),
            intArrayOf(110, 160, 80, 125),
        )
        for (y in 0 until h) {
            for (x in 0 until w) {
                val inside = boxes.any { r -> x in r[0] until (r[0] + r[2]) && y in r[1] until (r[1] + r[3]) }
                val c = if (inside) 30.toByte() else 250.toByte()
                buf.put(c).put(c).put(c).put(255.toByte())
            }
        }
        val panels = detectPanelsKotlinFallback(buf.array(), rtl = true)
        assertEquals(4, panels.size)
    }

    @Test
    fun guidedViewServiceSkipsCachingFallbackEmptyAndDeduplicatesInFlight() = runBlocking {
        GuidedViewService.clearCache()
        val page = PageImage(url = "https://example.test/page-retry.png", mediaAccess = MediaAccess.REMOTE_HTTP_ONLY)
        val attempts = AtomicInteger(0)
        val png = renderPng(
            400,
            600,
            Color.WHITE,
            listOf(
                intArrayOf(20, 20, 170, 250),
                intArrayOf(210, 20, 170, 250),
                intArrayOf(20, 310, 170, 250),
                intArrayOf(210, 310, 170, 250),
            ),
            Color(35, 35, 35),
        )

        val first = GuidedViewService.detectPanelsInternal(
            page = page,
            rtl = true,
            preferNative = false,
            generation = 1L,
            fetchBytes = {
                attempts.incrementAndGet()
                null
            },
            detectNative = { _, _ -> null },
        )
        assertEquals(GuidedViewService.FALLBACK_EMPTY_ENGINE, first.engine)
        assertNull(GuidedViewService.peek(page.url, rtl = true, mediaAccess = page.mediaAccess, generation = 1L))

        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val dedupPage = PageImage(url = "https://example.test/page-dedup.png", mediaAccess = MediaAccess.REMOTE_HTTP_ONLY)
        val fetchCount = AtomicInteger(0)
        val jobs = listOf(
            async {
                GuidedViewService.detectPanelsInternal(
                    page = dedupPage,
                    rtl = true,
                    preferNative = false,
                    generation = 1L,
                    fetchBytes = {
                        fetchCount.incrementAndGet()
                        started.complete(Unit)
                        gate.await()
                        png
                    },
                    detectNative = { _, _ -> null },
                )
            },
            async {
                started.await()
                GuidedViewService.detectPanelsInternal(
                    page = dedupPage,
                    rtl = true,
                    preferNative = false,
                    generation = 1L,
                    fetchBytes = {
                        fetchCount.incrementAndGet()
                        png
                    },
                    detectNative = { _, _ -> null },
                )
            },
        )
        started.await()
        gate.complete(Unit)
        val results = jobs.awaitAll()
        assertEquals(1, fetchCount.get())
        assertEquals(4, results[0].panels.size)
        assertEquals(4, results[1].panels.size)
        assertNotNull(GuidedViewService.peek(dedupPage.url, rtl = true, mediaAccess = dedupPage.mediaAccess, generation = 1L))
        assertNull(GuidedViewService.peek(dedupPage.url, rtl = true, mediaAccess = MediaAccess.TRUSTED_LOCAL, generation = 1L))
        assertNull(GuidedViewService.peek(dedupPage.url, rtl = true, mediaAccess = dedupPage.mediaAccess, generation = 2L))
        assertNotEquals(
            GuidedViewService.cacheKey(dedupPage.url, true, MediaAccess.REMOTE_HTTP_ONLY, 1L),
            GuidedViewService.cacheKey(dedupPage.url, true, MediaAccess.TRUSTED_LOCAL, 1L),
        )

        val cancelGate = CompletableDeferred<Unit>()
        val cancelStarted = CompletableDeferred<Unit>()
        val cancelPage = PageImage(url = "https://example.test/page-cancel.png", mediaAccess = MediaAccess.REMOTE_HTTP_ONLY)
        val firstWaiter = async {
            GuidedViewService.detectPanelsInternal(
                page = cancelPage,
                rtl = true,
                preferNative = false,
                generation = 1L,
                fetchBytes = {
                    cancelStarted.complete(Unit)
                    cancelGate.await()
                    png
                },
                detectNative = { _, _ -> null },
            )
        }
        cancelStarted.await()
        val secondWaiter = async {
            GuidedViewService.detectPanelsInternal(
                page = cancelPage,
                rtl = true,
                preferNative = false,
                generation = 1L,
                fetchBytes = { png },
                detectNative = { _, _ -> null },
            )
        }
        firstWaiter.cancelAndJoin()
        cancelGate.complete(Unit)
        val survived = secondWaiter.await()
        assertEquals(4, survived.panels.size)

        GuidedViewService.clearCache()
        assertNull(GuidedViewService.peek(dedupPage.url, rtl = true, mediaAccess = dedupPage.mediaAccess, generation = 1L))
    }

    @Test
    fun xyCutHandlesYonkomaTwoColumnRtl() {
        val rightTop = GuidedPanel(0.54f, 0.05f, 0.41f, 0.35f)
        val rightBottom = GuidedPanel(0.54f, 0.45f, 0.41f, 0.50f)
        val leftTop = GuidedPanel(0.05f, 0.05f, 0.41f, 0.45f)
        val leftBottom = GuidedPanel(0.05f, 0.55f, 0.41f, 0.40f)

        val sorted = sortPanelsReadingOrder(listOf(leftBottom, leftTop, rightBottom, rightTop), rtl = true)
        assertEquals(listOf(rightTop, rightBottom, leftTop, leftBottom), sorted)
    }

    @Test
    fun buildGuidedSequencePrependsOverviewWhenFullPageFirst() {
        val p1 = GuidedPanel(0.55f, 0.05f, 0.40f, 0.40f)
        val p2 = GuidedPanel(0.05f, 0.05f, 0.40f, 0.40f)
        val withOverview = buildGuidedSequence(listOf(p1, p2), fullPageFirst = true)
        assertEquals(3, withOverview.size)
        assertTrue(withOverview.first().isFullPage())
        assertEquals(p1, withOverview[1])

        val withoutOverview = buildGuidedSequence(listOf(p1, p2), fullPageFirst = false)
        assertEquals(listOf(p1, p2), withoutOverview)

        val single = buildGuidedSequence(listOf(p1), fullPageFirst = true)
        assertEquals(listOf(p1), single)
    }

    @Test
    fun parseDetectPanelsResponseExtractsSuggestedRtlAndWhitelistsPrefs() {
        val rtlJson = """{"ok":true,"provider":"dml","elapsed_ms":12,"suggested_rtl":true,"panels":[{"index":0,"box":[0.1,0.1,0.9,0.9],"confidence":0.92}]}"""
        val rtlReport = app.gamanga.desktop.core.translate.LocalOcrClient.parseDetectPanelsResponse(rtlJson)
        assertEquals(true, rtlReport.suggestedRtl)
        assertEquals("dml", rtlReport.providerUsed)
        assertEquals(1, rtlReport.panels.size)

        val noHintJson = """{"ok":true,"provider":"classic","elapsed_ms":4,"panels":[{"index":0,"box":[0.0,0.0,1.0,1.0],"confidence":1.0}]}"""
        val noHintReport = app.gamanga.desktop.core.translate.LocalOcrClient.parseDetectPanelsResponse(noHintJson)
        assertNull(noHintReport.suggestedRtl)

        assertTrue(ReaderSettings.KEY_GUIDED_DIRECTION in SettingsConfigCodec.ALLOWLIST_KEYS)
        assertTrue(ReaderSettings.KEY_GUIDED_WHEEL_MODE in SettingsConfigCodec.ALLOWLIST_KEYS)
        assertTrue(ReaderSettings.KEY_GUIDED_DIM_MASK in SettingsConfigCodec.ALLOWLIST_KEYS)
        assertTrue(ReaderSettings.KEY_GUIDED_FULL_PAGE_FIRST in SettingsConfigCodec.ALLOWLIST_KEYS)
        assertEquals(
            app.gamanga.desktop.model.GuidedDirectionMode.FOLLOW_READER,
            app.gamanga.desktop.model.GuidedDirectionMode.of(null),
        )
        assertEquals(
            app.gamanga.desktop.model.GuidedDirectionMode.RTL,
            app.gamanga.desktop.model.GuidedDirectionMode.of(app.gamanga.desktop.model.GuidedDirectionMode.RTL.name),
        )
        assertEquals(
            app.gamanga.desktop.model.GuidedWheelMode.STEP_PANEL,
            app.gamanga.desktop.model.GuidedWheelMode.of(null),
        )
        assertEquals(
            app.gamanga.desktop.model.GuidedWheelMode.FLIP_PAGE,
            app.gamanga.desktop.model.GuidedWheelMode.of(app.gamanga.desktop.model.GuidedWheelMode.FLIP_PAGE.name),
        )
        assertTrue(
            GuidedViewService.cacheKey("https://example.com/1.png", rtl = true, generation = 1L, modelInstalled = false) !=
                GuidedViewService.cacheKey("https://example.com/1.png", rtl = true, generation = 1L, modelInstalled = true),
        )
    }
}
