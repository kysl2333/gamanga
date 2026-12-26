package app.gamanga.desktop.ui.reader

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import app.gamanga.desktop.core.translate.AiTranslateItem
import app.gamanga.desktop.core.translate.TextBoxRect
import app.gamanga.desktop.core.translate.TranslateTargetLang
import app.gamanga.desktop.core.translate.TranslateTextDirection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BubbleTypesettingTest {

    @Test
    fun `auto direction chooses vertical for tall cjk bubble and horizontal for wide or english`() {
        assertTrue(
            shouldUseVerticalLayout(
                direction = TranslateTextDirection.AUTO,
                targetLang = TranslateTargetLang.ZH_CN,
                text = "你竟然敢到这里来！",
                boxWidthPx = 80f,
                boxHeightPx = 180f,
            ),
        )
        assertFalse(
            shouldUseVerticalLayout(
                direction = TranslateTextDirection.AUTO,
                targetLang = TranslateTargetLang.ZH_CN,
                text = "与此同时，在另一座城市里……",
                boxWidthPx = 240f,
                boxHeightPx = 70f,
            ),
        )
        assertFalse(
            shouldUseVerticalLayout(
                direction = TranslateTextDirection.AUTO,
                targetLang = TranslateTargetLang.EN,
                text = "Hold on! Wait for me!",
                boxWidthPx = 80f,
                boxHeightPx = 180f,
            ),
        )
        assertTrue(
            shouldUseVerticalLayout(
                direction = TranslateTextDirection.VERTICAL,
                targetLang = TranslateTargetLang.EN,
                text = "Test",
                boxWidthPx = 240f,
                boxHeightPx = 60f,
            ),
        )
        assertFalse(
            shouldUseVerticalLayout(
                direction = TranslateTextDirection.HORIZONTAL,
                targetLang = TranslateTargetLang.ZH_CN,
                text = "强制横排",
                boxWidthPx = 60f,
                boxHeightPx = 240f,
            ),
        )
    }

    @Test
    fun `vertical tokenizer maps punctuation, corner marks, tate-chu-yoko and rotated ascii`() {
        val tokens = tokenizeVerticalParagraph("「第12话」怎么会！？HP100，真的……")
        assertEquals("﹁", tokens.first().text)
        assertEquals(VerticalTokenKind.UPRIGHT, tokens.first().kind)

        val numTok = tokens.first { it.text == "12" }
        assertEquals(VerticalTokenKind.TATE_CHU_YOKO, numTok.kind)

        val bqTok = tokens.first { it.text == "!?" }
        assertEquals(VerticalTokenKind.TATE_CHU_YOKO, bqTok.kind)

        val asciiTok = tokens.first { it.text == "HP100" }
        assertEquals(VerticalTokenKind.ROTATED_RUN, asciiTok.kind)

        val commaTok = tokens.first { it.text == "，" }
        assertEquals(VerticalTokenKind.CORNER_PUNCT, commaTok.kind)

        assertTrue(tokens.any { it.text == "︙" && it.kind == VerticalTokenKind.UPRIGHT })
    }

    @Test
    fun `vertical bubble layout wraps into multiple columns and fits font size`() {
        val layout = layoutVerticalBubble(
            text = "这是一段比较长的漫画对白，用来验证竖排气泡会自动分列并缩放字号。",
            usableW = 72f,
            usableH = 140f,
        )
        assertTrue(layout.columns.size >= 2, "expected multiple columns, got ${layout.columns.size}")
        assertTrue(layout.fontSizeSp in 8.5f..19f)
        // Explicit newline starts a new column
        val multiPara = layoutVerticalBubble(text = "第一行\n第二行", usableW = 120f, usableH = 160f)
        assertEquals(2, multiPara.columns.size)
    }

    @Test
    fun `bubble font size scales up proportionally when page is zoomed in`() {
        val text = "憑著優越的體格跟天賦，我大三這年已經成功在柔道全運會上三連霸了"
        val normalVert = layoutVerticalBubble(text = text, usableW = 68f, usableH = 170f)
        val zoomedVert = layoutVerticalBubble(text = text, usableW = 204f, usableH = 510f)
        assertTrue(
            zoomedVert.fontSizeSp > normalVert.fontSizeSp * 2.2f && zoomedVert.fontSizeSp > 30f,
            "expected zoomed vertical font (${zoomedVert.fontSizeSp}) to scale well above normal (${normalVert.fontSizeSp})",
        )

        val normalHoriz = fitHorizontalBubbleFontSp(text = text, usableW = 180f, usableH = 80f)
        val zoomedHoriz = fitHorizontalBubbleFontSp(text = text, usableW = 540f, usableH = 240f)
        assertTrue(
            zoomedHoriz > normalHoriz * 2.2f && zoomedHoriz > 30f,
            "expected zoomed horizontal font ($zoomedHoriz) to scale well above normal ($normalHoriz)",
        )
    }

    @Test
    fun `orderTranslatePagesByPriority always puts current page first and sorts remaining ascending`() {
        assertEquals(listOf(22, 23), orderTranslatePagesByPriority(listOf(23, 22), currentPage = 22))
        assertEquals(listOf(23, 22), orderTranslatePagesByPriority(listOf(22, 23), currentPage = 23))
        assertEquals(listOf(5, 3, 4, 6), orderTranslatePagesByPriority(listOf(6, 3, 5, 4, 5), currentPage = 5))
        assertEquals(listOf(10, 11), orderTranslatePagesByPriority(listOf(11, 10), currentPage = 99))
    }

    @Test
    fun `vertical page bubble overlay renders visible dark ink pixels inside white bubbles`() {
        val items = listOf(
            AiTranslateItem(
                index = 1,
                kind = "dialogue",
                original = "test",
                translated = "あのおっさん、マジでキモいんだよね",
                box = TextBoxRect(left = 0.08f, top = 0.08f, right = 0.32f, bottom = 0.64f),
                isOval = true,
            ),
            AiTranslateItem(
                index = 2,
                kind = "dialogue",
                original = "test2",
                translated = "这可是我最喜欢的漫画！",
                box = TextBoxRect(left = 0.52f, top = 0.08f, right = 0.78f, bottom = 0.64f),
                isOval = true,
            ),
        )
        val scene = ImageComposeScene(
            width = 400,
            height = 500,
            density = Density(1f),
        ) {
            Box(Modifier.fillMaxSize()) {
                PageBubbleOverlay(
                    items = items,
                    textDirection = TranslateTextDirection.VERTICAL,
                    targetLang = TranslateTargetLang.JA,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        try {
            val bitmap = scene.render(nanoTime = 1_000_000L).toComposeImageBitmap()
            val pixels = bitmap.toPixelMap()

            fun countDarkPixelsIn(x0: Int, y0: Int, x1: Int, y1: Int): Int {
                var dark = 0
                for (y in y0 until y1) {
                    for (x in x0 until x1) {
                        val c = pixels[x, y]
                        if (c.alpha > 0.5f && (c.red + c.green + c.blue) / 3f < 0.35f) {
                            dark++
                        }
                    }
                }
                return dark
            }

            val jpDark = countDarkPixelsIn(32, 40, 128, 320)
            val zhDark = countDarkPixelsIn(208, 40, 312, 320)
            assertTrue(jpDark > 120, "expected visible dark text pixels in Japanese vertical bubble, got $jpDark")
            assertTrue(zhDark > 120, "expected visible dark text pixels in Chinese vertical bubble, got $zhDark")
        } finally {
            scene.close()
        }
    }
}
