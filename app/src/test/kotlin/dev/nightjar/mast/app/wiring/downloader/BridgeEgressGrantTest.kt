package dev.nightjar.mast.app.wiring.downloader

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.downloader.http.EgressGrant
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.ModuleRequest
import nightjar.contract.v1.ModuleResult
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BridgeEgressGrantTest {

    private class FakeBridge(private val answer: (ModuleRequest) -> BridgeReply<ModuleResult>) : BridgeRequests {
        /** Written from several threads in the latch tests. */
        val sent: MutableList<ModuleRequest> = Collections.synchronizedList(mutableListOf())

        fun sentNames(): List<String> = synchronized(sent) { sent.map { it.name } }

        override suspend fun sendCommand(
            kind: Command.Kind,
            payload: ByteString,
            timeoutMs: Long,
            readOnly: Boolean,
        ): BridgeReply<CommandResult> = BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        override suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult> =
            BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        override suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport> =
            BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        override suspend fun sendModule(request: ModuleRequest, timeoutMs: Long): BridgeReply<ModuleResult> {
            sent += request
            return answer(request)
        }
    }

    private fun v4(last: Int): InetAddress = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), last.toByte()))

    private fun answered(status: ExtStatus) = BridgeReply.Answered(ModuleResult(status = status))

    @Test
    fun aGrantSendsTheHostTheAddressesAndTheTimeToTheFirewallEndpoint() {
        val bridge = FakeBridge { answered(ExtStatus.EXT_STATUS_OK) }
        val grant = BridgeEgressGrant({ bridge })

        grant.open("Tiles.Example.", listOf(v4(34), v4(35), v4(34)))

        val request = bridge.sent.single()
        assertEquals(ModuleRequest.Endpoint.ENDPOINT_FIREWALL, request.endpoint)
        assertEquals(BridgeEgressGrant.DOWNLOAD_ALLOW, request.name)
        assertEquals("tiles.example", request.values["host"])
        assertEquals("93.184.216.34,93.184.216.35", request.values["addresses"])
        assertEquals(BridgeEgressGrant.GRANT_TTL_S.toString(), request.values["ttl_s"])
        assertEquals(BridgeEgressGrant.Outcome.OPEN, grant.lastOutcome)
    }

    @Test
    fun eachAnswerMapsToAnOutcomeAndNoneThrows() {
        val cases = listOf(
            answered(ExtStatus.EXT_STATUS_UNSUPPORTED) to BridgeEgressGrant.Outcome.NO_FIREWALL,
            answered(ExtStatus.EXT_STATUS_REFUSED) to BridgeEgressGrant.Outcome.REFUSED,
            BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED) to BridgeEgressGrant.Outcome.NOT_SENT,
            BridgeReply.Unknown(BridgeReplyReasons.CONNECTION_LOST) to BridgeEgressGrant.Outcome.UNKNOWN,
        )
        for ((reply, outcome) in cases) {
            val grant = BridgeEgressGrant({ FakeBridge { reply } })
            grant.open("tiles.example", listOf(v4(34)))
            assertEquals(outcome, grant.lastOutcome, reply.toString())
        }
    }

    @Test
    fun theLastBatchEndSendsTheRevokeRequestToTheFirewallEndpoint() {
        val bridge = FakeBridge { answered(ExtStatus.EXT_STATUS_OK) }
        val grant = BridgeEgressGrant({ bridge })
        grant.begin(setOf(TILES))

        grant.close(setOf(TILES))

        val request = bridge.sent.single()
        assertEquals(ModuleRequest.Endpoint.ENDPOINT_FIREWALL, request.endpoint)
        assertEquals(BridgeEgressGrant.DOWNLOAD_REVOKE, request.name)
        assertEquals(BridgeEgressGrant.Outcome.CLOSED, grant.lastOutcome)
        assertTrue(grant.heldHosts().isEmpty())
        assertEquals(0, grant.pendingCloses())
    }

    @Test
    fun aCloseThatIsNotSentLeavesTheOutcomeAndDoesNotThrow() {
        val grant = BridgeEgressGrant({ FakeBridge { BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED) } })

        grant.close(emptySet())

        assertEquals(BridgeEgressGrant.Outcome.NONE, grant.lastOutcome)
        assertEquals(0, grant.pendingCloses())
    }

    @Test
    fun twoBatchesOnOneHostCloseTheGrantsOnlyWhenTheSecondEnds() {
        val bridge = FakeBridge { answered(ExtStatus.EXT_STATUS_OK) }
        val grant = BridgeEgressGrant({ bridge })
        grant.begin(setOf("Tiles.Example."))
        grant.begin(setOf(TILES))
        assertEquals(mapOf(TILES to 2), grant.heldHosts())

        grant.close(setOf(TILES))
        assertTrue(bridge.sent.isEmpty(), "One batch still holds the host")
        assertEquals(mapOf(TILES to 1), grant.heldHosts())

        grant.close(setOf(TILES))
        assertEquals(listOf(BridgeEgressGrant.DOWNLOAD_REVOKE), bridge.sentNames())
    }

    @Test
    fun aCloseWithoutItsBeginNeverTakesAnotherBatchCountBelowItsValue() {
        val bridge = FakeBridge { answered(ExtStatus.EXT_STATUS_OK) }
        val grant = BridgeEgressGrant({ bridge })
        grant.begin(setOf(CELLS))

        grant.close(setOf(TILES))

        assertTrue(bridge.sent.isEmpty())
        assertEquals(mapOf(CELLS to 1), grant.heldHosts())
    }

    /**
     * Batch A (tiles) ends while batch B (cells) is in the middle of its download, on two threads.
     * A's end must send no revoke, so B's host stays granted. With a close that revokes at every
     * batch end, A's end sends the revoke and the first check fails.
     */
    @Test
    fun aBatchThatEndsDoesNotCutAnotherBatchThatIsStillDownloading() {
        val bridge = FakeBridge { answered(ExtStatus.EXT_STATUS_OK) }
        val grant = BridgeEgressGrant({ bridge })
        val bDownloading = CountDownLatch(1)
        val bMayFinish = CountDownLatch(1)
        val aEnded = CountDownLatch(1)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())

        val batchB = thread(name = "batch-b") {
            runCatching {
                grant.begin(setOf(CELLS))
                grant.open(CELLS, listOf(v4(10)))
                bDownloading.countDown()
                check(bMayFinish.await(WAIT_S, TimeUnit.SECONDS)) { "batch B was never released" }
                grant.close(setOf(CELLS))
            }.onFailure(errors::add)
        }
        val batchA = thread(name = "batch-a") {
            runCatching {
                check(bDownloading.await(WAIT_S, TimeUnit.SECONDS)) { "batch B never started" }
                grant.begin(setOf(TILES))
                grant.open(TILES, listOf(v4(20)))
                grant.close(setOf(TILES))
                aEnded.countDown()
            }.onFailure(errors::add)
        }

        assertTrue(aEnded.await(WAIT_S, TimeUnit.SECONDS), "batch A did not end")
        assertEquals(
            listOf(BridgeEgressGrant.DOWNLOAD_ALLOW, BridgeEgressGrant.DOWNLOAD_ALLOW),
            bridge.sentNames(),
            "Batch A ended while batch B downloads: no revoke may go out",
        )
        assertEquals(mapOf(CELLS to 1), grant.heldHosts())

        bMayFinish.countDown()
        batchA.join(WAIT_S * 1_000)
        batchB.join(WAIT_S * 1_000)

        assertTrue(errors.isEmpty(), errors.toString())
        assertEquals(BridgeEgressGrant.DOWNLOAD_REVOKE, bridge.sentNames().last())
        assertEquals(1, bridge.sentNames().count { it == BridgeEgressGrant.DOWNLOAD_REVOKE })
        assertTrue(grant.heldHosts().isEmpty())
    }

    /**
     * A new batch asks for its grant while the revoke of the last batch is still on its way. The
     * grant request must wait for the revoke answer, or the late revoke would remove the new grant.
     */
    @Test
    fun aGrantDuringARevokeWaitsForTheRevokeAnswer() {
        val revokeArrived = CountDownLatch(1)
        val releaseRevoke = CountDownLatch(1)
        val revokeOnItsWay = AtomicBoolean(false)
        val allowSawRevokeOnItsWay = AtomicBoolean(false)
        val bridge = FakeBridge { request ->
            if (request.name == BridgeEgressGrant.DOWNLOAD_REVOKE) {
                revokeOnItsWay.set(true)
                revokeArrived.countDown()
                releaseRevoke.await(WAIT_S, TimeUnit.SECONDS)
                revokeOnItsWay.set(false)
            } else if (revokeOnItsWay.get()) {
                allowSawRevokeOnItsWay.set(true)
            }
            answered(ExtStatus.EXT_STATUS_OK)
        }
        val grant = BridgeEgressGrant({ bridge })
        grant.begin(setOf(TILES))
        val opened = CountDownLatch(1)

        val ending = thread(name = "ending-batch") { grant.close(setOf(TILES)) }
        assertTrue(revokeArrived.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals(1, grant.pendingCloses())
        val starting = thread(name = "new-batch") {
            grant.begin(setOf(TILES))
            grant.open(TILES, listOf(v4(30)))
            opened.countDown()
        }

        assertFalse(opened.await(SHORT_MS, TimeUnit.MILLISECONDS), "The grant went out before the revoke answer")
        releaseRevoke.countDown()
        assertTrue(opened.await(WAIT_S, TimeUnit.SECONDS))
        ending.join(WAIT_S * 1_000)
        starting.join(WAIT_S * 1_000)

        assertFalse(allowSawRevokeOnItsWay.get())
        assertEquals(listOf(BridgeEgressGrant.DOWNLOAD_REVOKE, BridgeEgressGrant.DOWNLOAD_ALLOW), bridge.sentNames())
        assertEquals(BridgeEgressGrant.Outcome.OPEN, grant.lastOutcome)
        assertEquals(mapOf(TILES to 1), grant.heldHosts())
    }

    @Test
    fun aCancelledConnectionStopsWaitingForTheRevokeAndSendsNoGrant() {
        val revokeArrived = CountDownLatch(1)
        val releaseRevoke = CountDownLatch(1)
        val bridge = FakeBridge { request ->
            if (request.name == BridgeEgressGrant.DOWNLOAD_REVOKE) {
                revokeArrived.countDown()
                releaseRevoke.await(WAIT_S, TimeUnit.SECONDS)
            }
            answered(ExtStatus.EXT_STATUS_OK)
        }
        val grant = BridgeEgressGrant({ bridge })
        val ending = thread(name = "ending-batch") { grant.close(emptySet()) }
        assertTrue(revokeArrived.await(WAIT_S, TimeUnit.SECONDS))
        var interruptKept = false

        val cancelled = thread(name = "cancelled-call") {
            Thread.currentThread().interrupt()
            grant.open(TILES, listOf(v4(40)))
            interruptKept = Thread.currentThread().isInterrupted
        }
        cancelled.join(WAIT_S * 1_000)
        releaseRevoke.countDown()
        ending.join(WAIT_S * 1_000)

        assertTrue(interruptKept)
        assertEquals(listOf(BridgeEgressGrant.DOWNLOAD_REVOKE), bridge.sentNames())
        assertEquals(0, grant.pendingCloses())
    }

    @Test
    fun noRequestWithoutAHostOrAnAddress() {
        assertNull(BridgeEgressGrant.request(" . ", listOf(v4(1))))
        assertNull(BridgeEgressGrant.request("tiles.example", emptyList()))
    }

    @Test
    fun atMostTheGrantLimitOfAddressesIsSent() {
        val request = BridgeEgressGrant.request("tiles.example", (1..40).map(::v4))

        val sent = request?.values?.get("addresses")?.split(",").orEmpty()
        assertEquals(EgressGrant.MAX_ADDRESSES, sent.size)
        assertTrue(sent.all { it.startsWith("93.184.216.") })
    }

    @Test
    fun batchHostNamesAreCountedInTheBridgeFormAndBlankNamesAreLeftOut() {
        assertEquals(setOf(TILES), BridgeEgressGrant.names(setOf(" Tiles.Example. ", "tiles.example", " ", ".")))
    }

    private companion object {
        const val TILES = "tiles.example"
        const val CELLS = "cells.example"

        /** Upper bound for a latch wait; a pass never waits this long. */
        const val WAIT_S = 5L

        /** How long the grant must stay blocked to show that it waits for the revoke. */
        const val SHORT_MS = 300L
    }
}
