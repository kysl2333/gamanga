package app.gamanga.desktop.ui.reader

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReaderPointerIdleTest {

    @Test
    fun `shouldHideReaderCursor hides only after threshold when pages visible without overlays or errors`() {
        assertFalse(
            shouldHideReaderCursor(
                idleMillis = READER_CURSOR_IDLE_MS - 1L,
                hasPages = true,
                hasError = false,
                overlayOpen = false,
            ),
        )
        assertTrue(
            shouldHideReaderCursor(
                idleMillis = READER_CURSOR_IDLE_MS,
                hasPages = true,
                hasError = false,
                overlayOpen = false,
            ),
        )
        assertFalse(
            shouldHideReaderCursor(
                idleMillis = READER_CURSOR_IDLE_MS + 1000L,
                hasPages = false,
                hasError = false,
                overlayOpen = false,
            ),
        )
        assertFalse(
            shouldHideReaderCursor(
                idleMillis = READER_CURSOR_IDLE_MS + 1000L,
                hasPages = true,
                hasError = true,
                overlayOpen = false,
            ),
        )
        assertFalse(
            shouldHideReaderCursor(
                idleMillis = READER_CURSOR_IDLE_MS + 1000L,
                hasPages = true,
                hasError = false,
                overlayOpen = true,
            ),
        )
    }
}
