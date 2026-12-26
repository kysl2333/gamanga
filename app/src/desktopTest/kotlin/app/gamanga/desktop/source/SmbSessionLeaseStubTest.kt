package app.gamanga.desktop.source

import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SmbSessionLeaseStubTest {

    private class FakeSmbTransport(
        var reachable: Boolean = true,
        val existingConnections: MutableList<MappedNetworkEntry> = mutableListOf(),
        var listExistingConnectionsFailed: Boolean = false,
        val connectResults: MutableMap<String, Int> = mutableMapOf(),
        val hostSharesByHost: MutableMap<String, Result<List<SmbShareEntry>>> = mutableMapOf(),
        val verifyResultsByUnc: MutableMap<String, Result<Path>> = mutableMapOf(),
    ) : SmbTransport {
        val connectCalls = mutableListOf<Triple<String, String?, String>>()
        val disconnectCalls = mutableListOf<String>()

        override fun probePortReachable(host: String, timeoutMs: Int): Boolean = reachable

        override fun listExistingConnections(): List<MappedNetworkEntry>? =
            if (listExistingConnectionsFailed) null else existingConnections.toList()

        override fun connectShare(shareRoot: String, username: String?, password: String): Int {
            connectCalls += Triple(shareRoot, username, password)
            return connectResults[shareRoot.lowercase()] ?: 0
        }

        override fun disconnectShare(shareRoot: String): Int {
            disconnectCalls += shareRoot
            return 0
        }

        override fun listHostShares(host: String): Result<List<SmbShareEntry>> =
            hostSharesByHost[host.lowercase()]
                ?: Result.success(listOf(SmbShareEntry("Comics", "\\\\$host\\Comics")))

        override fun verifyDirectoryAccessible(uncPath: String): Result<Path> =
            verifyResultsByUnc[uncPath.lowercase()]
                ?: Result.success(Paths.get(uncPath))
    }

    @AfterTest
    fun tearDown() {
        SmbLibraryConnector.resetForTesting()
    }

    @Test
    fun `host share probe releases temporary app-owned IPC session on both success and failure`() {
        val fake = FakeSmbTransport()
        SmbLibraryConnector.resetForTesting(fake)

        val okRes = SmbLibraryConnector.listHostShares("192.0.2.50", "alice", "secret")
        assertTrue(okRes.isSuccess)
        assertEquals(listOf("\\\\192.0.2.50\\IPC$"), fake.connectCalls.map { it.first })
        assertEquals(listOf("\\\\192.0.2.50\\IPC$"), fake.disconnectCalls)
        assertEquals(0, SmbLibraryConnector.activeBorrowerCount("\\\\192.0.2.50\\IPC$"))

        fake.hostSharesByHost["192.0.2.50"] = Result.failure(IllegalStateException("access denied"))
        val failRes = SmbLibraryConnector.listHostShares("192.0.2.50", "bob", "secret2")
        assertTrue(failRes.isFailure)
        assertEquals(2, fake.connectCalls.size)
        assertEquals(2, fake.disconnectCalls.size)
        assertEquals(0, SmbLibraryConnector.activeBorrowerCount("\\\\192.0.2.50\\IPC$"))
    }

    @Test
    fun `validation failure releases app-owned share session immediately`() {
        val fake = FakeSmbTransport(
            verifyResultsByUnc = mutableMapOf(
                "\\\\192.0.2.50\\comics" to Result.failure(IllegalArgumentException("directory missing"))
            )
        )
        SmbLibraryConnector.resetForTesting(fake)

        val res = SmbLibraryConnector.connectAndVerifySmbWithLease("\\\\192.0.2.50\\comics", "alice", "secret")
        assertTrue(res.isFailure)
        assertEquals(listOf("\\\\192.0.2.50\\comics"), fake.connectCalls.map { it.first })
        assertEquals(listOf("\\\\192.0.2.50\\comics"), fake.disconnectCalls)
        assertEquals(0, SmbLibraryConnector.activeBorrowerCount("\\\\192.0.2.50\\comics"))
    }

    @Test
    fun `cancelled import releases app-owned share session when no other borrowers remain`() {
        val fake = FakeSmbTransport()
        SmbLibraryConnector.resetForTesting(fake)

        val verified = SmbLibraryConnector.connectAndVerifySmbWithLease("\\\\192.0.2.50\\comics", "alice", "secret")
            .getOrThrow()
        assertTrue(verified.lease.appOwned)
        assertEquals(1, SmbLibraryConnector.activeBorrowerCount("\\\\192.0.2.50\\comics"))
        assertTrue(fake.disconnectCalls.isEmpty())

        // Simulate user dismissing the folder picker without importing
        verified.lease.close()
        assertTrue(verified.lease.isReleased)
        assertEquals(0, SmbLibraryConnector.activeBorrowerCount("\\\\192.0.2.50\\comics"))
        assertEquals(listOf("\\\\192.0.2.50\\comics"), fake.disconnectCalls)
    }

    @Test
    fun `successful import hands off lease ownership and keeps session alive while borrowed`() {
        val fake = FakeSmbTransport()
        SmbLibraryConnector.resetForTesting(fake)

        val shareRoot = "\\\\192.0.2.50\\comics"
        val verified = SmbLibraryConnector.connectAndVerifySmbWithLease(shareRoot, "alice", "secret").getOrThrow()
        SmbLibraryConnector.retainLeaseForWatchRoot(shareRoot, verified.lease)

        assertTrue(verified.lease.isReleased)
        assertTrue(fake.disconnectCalls.isEmpty())
        assertTrue(SmbLibraryConnector.isAppOwnedSessionActive(shareRoot))
        assertEquals(1, SmbLibraryConnector.activeBorrowerCount(shareRoot))

        // A second temporary borrower on the same share cancelling must not disconnect the retained watch root
        val second = SmbLibraryConnector.connectAndVerifySmbWithLease(shareRoot, "alice", "secret").getOrThrow()
        assertEquals(2, SmbLibraryConnector.activeBorrowerCount(shareRoot))
        second.lease.close()
        assertEquals(1, SmbLibraryConnector.activeBorrowerCount(shareRoot))
        assertTrue(fake.disconnectCalls.isEmpty())

        // Releasing the retained watch root drops the last borrower and disconnects once
        SmbLibraryConnector.releaseWatchRootLease(shareRoot)
        assertEquals(0, SmbLibraryConnector.activeBorrowerCount(shareRoot))
        assertFalse(SmbLibraryConnector.isAppOwnedSessionActive(shareRoot))
        assertEquals(listOf(shareRoot), fake.disconnectCalls)
    }

    @Test
    fun `pre-existing system or user-mapped SMB sessions are never disconnected`() {
        val fake = FakeSmbTransport(
            existingConnections = mutableListOf(
                MappedNetworkEntry(localDrive = "Z:", remoteUnc = "\\\\192.0.2.50\\Comics"),
                MappedNetworkEntry(localDrive = null, remoteUnc = "\\\\192.0.2.50\\IPC$"),
            )
        )
        SmbLibraryConnector.resetForTesting(fake)

        val sharesRes = SmbLibraryConnector.listHostShares("192.0.2.50", "alice", "secret")
        assertTrue(sharesRes.isSuccess)

        val verified = SmbLibraryConnector.connectAndVerifySmbWithLease("\\\\192.0.2.50\\comics", "alice", "secret")
            .getOrThrow()
        assertFalse(verified.lease.appOwned)
        verified.lease.close()

        assertTrue(fake.connectCalls.isEmpty(), "should not overwrite existing system SMB connections")
        assertTrue(fake.disconnectCalls.isEmpty(), "must never disconnect pre-existing user/system SMB sessions")
    }

    @Test
    fun `unknown existing connection enumeration marks lease non-app-owned and never disconnects`() {
        val fake = FakeSmbTransport(listExistingConnectionsFailed = true)
        SmbLibraryConnector.resetForTesting(fake)

        val shareRoot = "\\\\192.0.2.50\\comics"
        val verified = SmbLibraryConnector.connectAndVerifySmbWithLease(shareRoot, "alice", "secret")
            .getOrThrow()
        assertEquals(listOf(shareRoot), fake.connectCalls.map { it.first })
        assertFalse(verified.lease.appOwned)
        assertFalse(SmbLibraryConnector.isAppOwnedSessionActive(shareRoot))

        verified.lease.close()
        assertTrue(verified.lease.isReleased)
        assertEquals(0, SmbLibraryConnector.activeBorrowerCount(shareRoot))
        assertTrue(fake.disconnectCalls.isEmpty(), "must never disconnect when prior session ownership is unknown")
    }

    @Test
    fun `releaseAllWatchRootLeases closes all retained app-owned watch root leases`() {
        val fake = FakeSmbTransport()
        SmbLibraryConnector.resetForTesting(fake)

        val shareA = "\\\\192.0.2.50\\comicsA"
        val shareB = "\\\\192.0.2.50\\comicsB"
        val verifiedA = SmbLibraryConnector.connectAndVerifySmbWithLease(shareA, "alice", "secret").getOrThrow()
        val verifiedB = SmbLibraryConnector.connectAndVerifySmbWithLease(shareB, "alice", "secret").getOrThrow()
        SmbLibraryConnector.retainLeaseForWatchRoot(shareA, verifiedA.lease)
        SmbLibraryConnector.retainLeaseForWatchRoot(shareB, verifiedB.lease)

        assertTrue(fake.disconnectCalls.isEmpty())
        SmbLibraryConnector.releaseAllWatchRootLeases()
        assertEquals(0, SmbLibraryConnector.activeBorrowerCount(shareA))
        assertEquals(0, SmbLibraryConnector.activeBorrowerCount(shareB))
        assertEquals(setOf(shareA, shareB), fake.disconnectCalls.toSet())
    }
}
