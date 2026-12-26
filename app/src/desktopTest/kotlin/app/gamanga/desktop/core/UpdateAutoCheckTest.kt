package app.gamanga.desktop.core

import app.gamanga.desktop.source.Http
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateAutoCheckTest {

    @Test
    fun `shouldAutoCheck respects enabled flag pureLocalMode and 24h cooldown`() {
        val now = 1_000_000_000_000L
        assertFalse(UpdateChecker.shouldAutoCheck(false, false, 0L, now))
        assertFalse(UpdateChecker.shouldAutoCheck(true, true, 0L, now))
        assertTrue(UpdateChecker.shouldAutoCheck(true, false, 0L, now))
        assertFalse(
            UpdateChecker.shouldAutoCheck(
                autoCheckEnabled = true,
                pureLocalMode = false,
                lastCheckAtMs = now - UpdateChecker.AUTO_CHECK_INTERVAL_MS + 1000L,
                nowMs = now,
            ),
        )
        assertTrue(
            UpdateChecker.shouldAutoCheck(
                autoCheckEnabled = true,
                pureLocalMode = false,
                lastCheckAtMs = now - UpdateChecker.AUTO_CHECK_INTERVAL_MS,
                nowMs = now,
            ),
        )
    }

    @Test
    fun `checkLatestConditional handles 304 not modified and ignores dismissed version`() {
        runBlocking {
            val notMod = UpdateChecker.checkLatestConditional(
                currentVersion = "1.5.0",
                cachedEtag = "\"etag-1\"",
                nowMs = 5555L,
            ) { _, etag ->
                assertEquals("\"etag-1\"", etag)
                Http.ConditionalTextResponse(status = 304, body = "", etag = "\"etag-1\"")
            }
            assertIs<UpdateCheckOutcome.NotModified>(notMod.outcome)
            assertEquals("\"etag-1\"", notMod.etag)

            val availRes = UpdateChecker.checkLatestConditional(
                currentVersion = "1.5.0",
                cachedEtag = "\"etag-1\"",
                nowMs = 6666L,
            ) { _, _ ->
                Http.ConditionalTextResponse(
                    status = 200,
                    body = """{"tag_name":"v1.6.0","html_url":"https://github.com/kysl2333/gamanga/releases/tag/v1.6.0"}""",
                    etag = "\"etag-2\"",
                )
            }
            val avail = assertIs<UpdateCheckOutcome.UpdateAvailable>(availRes.outcome)
            assertEquals("\"etag-2\"", availRes.etag)
            assertNull(UpdateChecker.shouldNotifyUpdate(avail, "1.6.0"))
            assertNull(UpdateChecker.shouldNotifyUpdate(avail, "v1.6.0"))
            assertNotNull(UpdateChecker.shouldNotifyUpdate(avail, "1.5.9"))
            assertNotNull(UpdateChecker.shouldNotifyUpdate(avail, null))
        }
    }
}
