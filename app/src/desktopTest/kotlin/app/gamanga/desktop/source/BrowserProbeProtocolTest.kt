package app.gamanga.desktop.source

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowserProbeProtocolTest {

    @Test
    fun probeLanding_validatesStructuredOriginSchemePortAliasesAndCanonicalPath() {
        val target = "https://www.mangacopy.com/comic/demo/chapter/1"

        // Valid exact and www/trailing-slash equivalent landings
        assertTrue(isProbeLanded("https://www.mangacopy.com/comic/demo/chapter/1", target, expectHost = "mangacopy.com", requireTargetPathMatch = true))
        assertTrue(isProbeLanded("https://mangacopy.com/comic/demo/chapter/1/", target, expectHost = "mangacopy.com", requireTargetPathMatch = true))
        assertTrue(isProbeLanded("https://m.mangacopy.com/comic/demo/chapter/1", target, expectHost = "mangacopy.com", requireTargetPathMatch = true))

        // Explicit allowed domain alias (legitimate mirror migration)
        assertTrue(
            isProbeLanded(
                actualUrl = "https://godamh.com/manga/slug/ch-1/",
                targetUrl = "https://m.g-mh.org/manga/slug/ch-1",
                expectHost = "m.g-mh.org",
                allowedHostAliases = setOf("godamh.com", "baozimh.org"),
                requireTargetPathMatch = true,
            ),
        )

        // Reject error/blank/non-http schemes
        assertFalse(isProbeLanded("", target, expectHost = "mangacopy.com"))
        assertFalse(isProbeLanded("about:blank", target, expectHost = "mangacopy.com"))
        assertFalse(isProbeLanded("chrome-error://chromewebdata/", target, expectHost = "mangacopy.com"))
        assertFalse(isProbeLanded("data:text/html,mangacopy.com", target, expectHost = "mangacopy.com"))

        // Reject substring/lookalike host spoofing
        assertFalse(isProbeLanded("https://evilmangacopy.com/comic/demo/chapter/1", target, expectHost = "mangacopy.com"))
        assertFalse(isProbeLanded("https://mangacopy.com.evil.com/comic/demo/chapter/1", target, expectHost = "mangacopy.com"))
        assertFalse(isProbeLanded("https://evil.com/mangacopy.com/comic/demo/chapter/1", target, expectHost = "mangacopy.com"))

        // Reject scheme and port mismatches
        assertFalse(isProbeLanded("http://www.mangacopy.com/comic/demo/chapter/1", target, expectHost = "mangacopy.com"))
        assertFalse(isProbeLanded("https://www.mangacopy.com:8443/comic/demo/chapter/1", target, expectHost = "mangacopy.com"))

        // Reject prefix-overlap paths when exact target path match is required
        assertFalse(isProbeLanded("https://www.mangacopy.com/comic/demo/chapter/10", target, expectHost = "mangacopy.com", requireTargetPathMatch = true))
        assertFalse(isProbeLanded("https://www.mangacopy.com/comic/demo/chapter/1/extra", target, expectHost = "mangacopy.com", requireTargetPathMatch = true))

        // Reuse comparison enforces scheme and port
        assertTrue(isSamePageUrl("https://www.mangacopy.com/comic/demo/chapter/1/", "https://mangacopy.com/comic/demo/chapter/1"))
        assertFalse(isSamePageUrl("http://www.mangacopy.com/comic/demo/chapter/1", "https://mangacopy.com/comic/demo/chapter/1"))
        assertFalse(isSamePageUrl("https://mangacopy.com:8443/comic/demo/chapter/1", "https://mangacopy.com/comic/demo/chapter/1"))
    }

    @Test
    fun probeReceiptProtocol_rejectsStaleRoundWrongPhaseAndOversizedPayloads() {
        val roundA = "r1_abcde"
        val roundB = "r2_12345"

        // Valid length and pending receipts for current round
        assertEquals(
            ProbeReceiptProtocol.LengthReceipt.Ready(128),
            ProbeReceiptProtocol.parseLengthReceipt("GAJS:$roundB:L:128:E", roundB),
        )
        assertEquals(
            ProbeReceiptProtocol.LengthReceipt.Pending,
            ProbeReceiptProtocol.parseLengthReceipt("GAJS:$roundB:L:-1:E", roundB),
        )
        assertTrue(
            ProbeReceiptProtocol.parseLengthReceipt("GAJS:$roundB:ERR:boom", roundB) is ProbeReceiptProtocol.LengthReceipt.Error,
        )

        // Late callback from previous round must be ignored
        assertEquals(
            ProbeReceiptProtocol.LengthReceipt.Ignored,
            ProbeReceiptProtocol.parseLengthReceipt("GAJS:$roundA:L:128:E", roundB),
        )

        // Wrong phase (chunk receipt arriving during length poll) must be ignored
        assertEquals(
            ProbeReceiptProtocol.LengthReceipt.Ignored,
            ProbeReceiptProtocol.parseLengthReceipt("GAJS:$roundB:C:0:{\"ok\":true}", roundB),
        )

        // Oversized title must be rejected before parsing
        val hugeTitle = "GAJS:$roundB:L:128:E" + "x".repeat(ProbeReceiptProtocol.MAX_TITLE_CHARS + 10)
        assertEquals(
            ProbeReceiptProtocol.LengthReceipt.Ignored,
            ProbeReceiptProtocol.parseLengthReceipt(hugeTitle, roundB),
        )

        // Declared payload length exceeding cap must fail immediately before buffer allocation
        val tooLarge = ProbeReceiptProtocol.parseLengthReceipt(
            "GAJS:$roundB:L:${ProbeReceiptProtocol.MAX_PAYLOAD_CHARS + 1}:E",
            roundB,
        )
        assertTrue(tooLarge is ProbeReceiptProtocol.LengthReceipt.Error)

        // Chunk receipt checks roundId, sequence number, and max chunk length
        assertEquals("{\"a\":1}", ProbeReceiptProtocol.parseChunkReceipt("GAJS:$roundB:C:0:{\"a\":1}", roundB, expectedSeq = 0))
        assertNull(ProbeReceiptProtocol.parseChunkReceipt("GAJS:$roundA:C:0:{\"a\":1}", roundB, expectedSeq = 0))
        assertNull(ProbeReceiptProtocol.parseChunkReceipt("GAJS:$roundB:C:1:{\"a\":1}", roundB, expectedSeq = 0))
        assertNull(
            ProbeReceiptProtocol.parseChunkReceipt(
                "GAJS:$roundB:C:0:" + "a".repeat(ProbeReceiptProtocol.CHUNK_SIZE + 1),
                roundB,
                expectedSeq = 0,
            ),
        )
    }
}
