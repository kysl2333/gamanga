package app.gamanga.desktop.ui.reader

import java.awt.Cursor
import java.awt.Point
import java.awt.Toolkit
import java.awt.image.BufferedImage

internal const val READER_CURSOR_IDLE_MS = 2_500L

internal fun shouldHideReaderCursor(
    idleMillis: Long,
    hasPages: Boolean,
    hasError: Boolean,
    overlayOpen: Boolean,
    thresholdMillis: Long = READER_CURSOR_IDLE_MS,
): Boolean = hasPages && !hasError && !overlayOpen && idleMillis >= thresholdMillis

internal val READER_HIDDEN_CURSOR: Cursor by lazy {
    val img = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
    Toolkit.getDefaultToolkit().createCustomCursor(img, Point(0, 0), "gamanga-hidden-cursor")
}
