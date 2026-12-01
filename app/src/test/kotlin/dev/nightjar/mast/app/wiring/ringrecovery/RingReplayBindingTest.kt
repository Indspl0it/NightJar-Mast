package dev.nightjar.mast.app.wiring.ringrecovery

import dev.nightjar.mast.app.wiring.recorder.SimIdTable
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.runtime.BootIdSource
import dev.nightjar.mast.store.api.EventRow
import kotlinx.coroutines.runBlocking
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.RingEvents
import nightjar.contract.v1.RingReplay
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RingReplayBindingTest {

    private class FakeBridge(
        private val parts: List<List<NormalizedEvent>>,
        private val reply: (Int) -> BridgeReply<RingEvents>,
    ) : BridgeRequests {
        val requests = mutableListOf<RingReplay>()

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

        override suspend fun sendRingReplay(
            request: RingReplay,
            timeoutMs: Long,
            onEvents: suspend (List<NormalizedEvent>) -> Unit,
        ): BridgeReply<RingEvents> {
            requests += request
            parts.forEach { onEvents(it) }
            return reply(parts.sumOf { it.size })
        }
    }

    private val clock = object : Clock {
        // This boot started at 990,000 ms wall time, and is 10 s old.
        override fun elapsedNs(): Long = 10_000_000_000L
        override fun wallMs(): Long = 1_000_000L
    }

    private suspend fun replay(bridge: FakeBridge): BridgeRingReplay {
        val sims = SimIdTable { _, _ -> null }
        sims.update(emptyList(), 0L)
        return BridgeRingReplay({ bridge }, { "boot-1" }, sims, clock)
    }

    /** An event of this boot, [elapsedS] seconds after the boot start. */
    private fun event(seq: Long, elapsedS: Long) = NormalizedEvent(
        seq = seq,
        ts_elapsed_ns = elapsedS * 1_000_000_000L,
        ts_wall_ms = 990_000L + elapsedS * 1_000L,
        backend = "qualcomm",
    )

    private fun ok(missing: Long = 0L) = BridgeReply.Answered(
        RingEvents(status = ExtStatus.EXT_STATUS_OK, missing = missing, last = true),
    )

    @Test
    fun everyPartBecomesRowsAndTheResultCountsThem() = runBlocking {
        val bridge = FakeBridge(listOf(listOf(event(1, 5), event(2, 4)), listOf(event(3, 6)))) { ok(missing = 7L) }
        val delivered = mutableListOf<List<EventRow>>()
        val result = replay(bridge).replayAll { delivered += it }

        assertEquals(listOf(2, 1), delivered.map { it.size })
        assertEquals(3L, result.events)
        assertEquals(994_000L, result.oldestTsMs)
        assertEquals(7L, result.missing)
        assertEquals(listOf(1L, 2L, 3L), delivered.flatten().map { it.seq })
        assertTrue(delivered.flatten().all { it.bootId == "boot-1" && it.cellKey == null })
        // The request asks for the whole ring: from the oldest to the largest unsigned sequence.
        assertEquals(0L, bridge.requests.single().from_seq)
        assertEquals(-1L, bridge.requests.single().to_seq)
    }

    @Test
    fun anEmptyRingGivesAnEmptyResult() = runBlocking {
        val result = replay(FakeBridge(emptyList()) { ok() }).replayAll { error("no rows expected") }
        assertEquals(0L, result.events)
        assertNull(result.oldestTsMs)
    }

    @Test
    fun aRefusedOrUnansweredReplayThrowsSoTheRecoveryKnows(): Unit = runBlocking<Unit> {
        val refused = FakeBridge(emptyList()) {
            BridgeReply.Answered(RingEvents(status = ExtStatus.EXT_STATUS_REFUSED, error_code = "setup_incomplete", last = true))
        }
        assertFailsWith<IllegalStateException> { replay(refused).replayAll { } }

        val lost = FakeBridge(emptyList()) { BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT) }
        assertFailsWith<IllegalStateException> { replay(lost).replayAll { } }

        val down = FakeBridge(emptyList()) { BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED) }
        assertFailsWith<IllegalStateException> { replay(down).replayAll { } }
    }

    @Test
    fun anEventOfAnEarlierBootGetsTheUnknownBootId() = runBlocking {
        val earlierWall = event(1, 5).copy(ts_wall_ms = 500_000L)
        val inTheFuture = event(2, 60)
        val noWallTime = event(3, 5).copy(ts_wall_ms = 0L)
        val bridge = FakeBridge(listOf(listOf(earlierWall, inTheFuture, noWallTime, event(4, 7)))) { ok() }
        val rows = mutableListOf<EventRow>()
        replay(bridge).replayAll { rows += it }
        assertEquals(listOf("unknown", "unknown", "boot-1", "boot-1"), rows.map { it.bootId })
    }

    @Test
    fun theBootIdIsTheCurrentOneOrUnknown() = runBlocking {
        val sims = SimIdTable { _, _ -> null }
        sims.update(emptyList(), 0L)
        val bridge = FakeBridge(listOf(listOf(event(1, 5)))) { ok() }
        val rows = mutableListOf<EventRow>()
        BridgeRingReplay({ bridge }, BootIdSource { null }, sims, clock).replayAll { rows += it }
        assertEquals("unknown", rows.single().bootId)
    }
}
