package app.gamanga.desktop.ui

import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.SourceManga
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowseNavCommandTest {

    @Test
    fun searchKeywordCommandFillsAndSearchesWithoutBlankKeywordCancellation() {
        val gate = BrowseNavCommandGate()
        val action = gate.consume(
            BrowseNavCommand.SearchKeyword(id = 1L, keyword = "海贼王", autoSubmit = true),
        )
        assertEquals(BrowseNavAction.FillAndSearch("海贼王"), action)
        assertEquals(1L, gate.lastConsumedCommandId)

        val fillOnly = gate.consume(
            BrowseNavCommand.SearchKeyword(id = 2L, keyword = "钢之炼金术师", autoSubmit = false),
        )
        assertEquals(BrowseNavAction.FillOnlyAndClearSearch("钢之炼金术师"), fillOnly)

        val blankCmd = gate.consume(
            BrowseNavCommand.SearchKeyword(id = 3L, keyword = "   ", autoSubmit = true),
        )
        assertNull(blankCmd)
    }

    @Test
    fun openDetailAfterConsumedCloseDetailDoesNotReplayClose() {
        val gate = BrowseNavCommandGate()
        assertEquals(BrowseNavAction.CloseDetail, gate.consume(BrowseNavCommand.CloseDetail(id = 1L)))

        val manga = SourceManga(sourceId = "m-100", title = "进击的巨人")
        val openAction = gate.consume(
            BrowseNavCommand.OpenDetail(id = 2L, source = SourceType.KOMIIC, manga = manga),
        )
        assertEquals(BrowseNavAction.OpenDetail(SourceType.KOMIIC, manga), openAction)

        // 旧 CloseDetail 即使在重组中残留，也因 ID 已小于 lastConsumedCommandId 被忽略
        assertNull(gate.consume(BrowseNavCommand.CloseDetail(id = 1L)))
    }

    @Test
    fun duplicateOrStaleCommandIdIsIgnoredIdempotently() {
        val gate = BrowseNavCommandGate()
        val cmd = BrowseNavCommand.SearchKeyword(id = 5L, keyword = "火影忍者", autoSubmit = true)
        assertEquals(BrowseNavAction.FillAndSearch("火影忍者"), gate.consume(cmd))
        assertNull(gate.consume(cmd))
        assertNull(gate.consume(BrowseNavCommand.SearchKeyword(id = 4L, keyword = "旧词", autoSubmit = true)))
        assertNull(gate.consume(BrowseNavCommand.CloseDetail(id = 0L)))
    }

    @Test
    fun userBlankInputTriggersClearWhileReturningWithNullCommandPreservesSession() {
        val gate = BrowseNavCommandGate()
        assertNull(gate.consume(null))
        assertTrue(gate.shouldClearSearchOnUserInput(""))
        assertTrue(gate.shouldClearSearchOnUserInput("   "))
        assertFalse(gate.shouldClearSearchOnUserInput("一"))
    }
}
