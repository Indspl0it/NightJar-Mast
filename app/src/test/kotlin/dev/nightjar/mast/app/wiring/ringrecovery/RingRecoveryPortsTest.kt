package dev.nightjar.mast.app.wiring.ringrecovery

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.replay.rescore.RescoredBy
import kotlinx.coroutines.runBlocking
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.ExtAck
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.RingClear
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RingRecoveryPortsTest {

    private class FakeBridge(private val clear: BridgeReply<ExtAck>) : BridgeRequests {
        val clears = mutableListOf<RingClear>()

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

        override suspend fun sendRingClear(request: RingClear, timeoutMs: Long): BridgeReply<ExtAck> {
            clears += request
            return clear
        }
    }

    @Test
    fun clearIsTrueOnlyWhenTheBridgeConfirmed() = runBlocking {
        val ok = FakeBridge(BridgeReply.Answered(ExtAck(status = ExtStatus.EXT_STATUS_OK)))
        assertTrue(BridgeRingClear { ok }.clearRing())
        assertEquals(-1L, ok.clears.single().up_to_seq)

        val refused = FakeBridge(BridgeReply.Answered(ExtAck(status = ExtStatus.EXT_STATUS_UNSUPPORTED)))
        assertFalse(BridgeRingClear { refused }.clearRing())

        val silent = FakeBridge(BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT))
        assertFalse(BridgeRingClear { silent }.clearRing())

        val down = FakeBridge(BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED))
        assertFalse(BridgeRingClear { down }.clearRing())
    }

    @Test
    fun rescoreLogKeepsOneLinePerIncidentAndTrimsTheOldestHalf() = runBlocking {
        val file = File.createTempFile("rescore", ".log")
        try {
            val log = FileRescoreLog(file, maxBytes = 64L)
            repeat(10) { log.record(IncidentId(it.toLong()), RescoredBy(listOf("a@1", "b@2"), 1_000L + it)) }
            val lines = file.readLines()
            assertTrue(lines.isNotEmpty() && lines.size < 10, "old lines are dropped: ${lines.size}")
            assertEquals("9,1009,a@1+b@2", lines.last())
        } finally {
            file.delete()
        }
    }
}
