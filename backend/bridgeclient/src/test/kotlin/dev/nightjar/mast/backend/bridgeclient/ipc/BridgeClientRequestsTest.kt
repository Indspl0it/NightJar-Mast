package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.async
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.Frame
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Test

class BridgeClientRequestsTest {

    @Test
    fun commandGetsTheAnswerWithItsId() = runBridgeTest {
        val bridge = FakeBridge().apply {
            commandAnswer = {
                CommandResult(
                    id = it.id,
                    status = CommandResult.Status.STATUS_OK,
                    payload = byteArrayOf(9, 8).toByteString(),
                )
            }
        }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val reply = client.sendCommand(Command.Kind.KIND_VERNO, ByteString.EMPTY, 1_000L, readOnly = true)
            assertThat(reply).isInstanceOf(BridgeReply.Answered::class.java)
            val result = (reply as BridgeReply.Answered<CommandResult>).value
            assertThat(result.payload).isEqualTo(byteArrayOf(9, 8).toByteString())
            val sent = bridge.receivedOf { it.command }.single()
            assertThat(sent.id).isEqualTo(result.id)
            assertThat(sent.id).isNotEqualTo(0L)
            assertThat(sent.kind).isEqualTo(Command.Kind.KIND_VERNO)
            assertThat(sent.read_only).isTrue()
            assertThat(sent.timeout_ms).isEqualTo(1_000)
        } finally {
            client.stop()
        }
    }

    @Test
    fun commandWithoutAnswerTimesOutAsUnknown() = runBridgeTest {
        val bridge = FakeBridge().apply { commandAnswer = { null } }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val reply = client.sendCommand(Command.Kind.KIND_PROBE, ByteString.EMPTY, 100L, readOnly = true)
            assertThat(reply).isEqualTo(BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT))
        } finally {
            client.stop()
        }
    }

    @Test
    fun lateAnswerIsCounted() = runBridgeTest {
        val bridge = FakeBridge().apply { commandAnswer = { null } }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            client.sendCommand(Command.Kind.KIND_PROBE, ByteString.EMPTY, 50L, readOnly = true)
            val id = bridge.receivedOf { it.command }.single().id
            bridge.send(
                Frame(
                    command_result = CommandResult(id = id, status = CommandResult.Status.STATUS_OK),
                ),
            )
            eventually { client.stats.value.lateReplies == 1L }
        } finally {
            client.stop()
        }
    }

    @Test
    fun unknownKindIsNeverSent() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val unknown = client.sendCommand(Command.Kind.KIND_UNSPECIFIED, ByteString.EMPTY, 0L, readOnly = true)
            assertThat(unknown).isEqualTo(BridgeReply.NotSent(BridgeReplyReasons.UNKNOWN_KIND))
            assertThat(bridge.received.none { it.command != null }).isTrue()
        } finally {
            client.stop()
        }
    }

    @Test
    fun commandOverTheChunkCapIsNotSentAndTheSessionStaysUp() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val payload = ByteArray(16 * 1024 * 1024 + 1).toByteString()
            val reply = client.sendCommand(Command.Kind.KIND_QMI_REQUEST, payload, 0L, readOnly = true)
            assertThat(reply).isEqualTo(BridgeReply.NotSent(BridgeReplyReasons.FRAME_TOO_LARGE))
            assertThat(bridge.received.none { it.command != null }).isTrue()
            assertThat(client.health.value.state).isEqualTo(BridgeState.UP)
        } finally {
            client.stop()
        }
    }

    @Test
    fun largeCommandUnderTheCapIsSentInPartsAndAnswered() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val payload = ByteArray(1_048_577).toByteString()
            val reply = client.sendCommand(Command.Kind.KIND_QMI_REQUEST, payload, 0L, readOnly = true)
            assertThat(reply).isInstanceOf(BridgeReply.Answered::class.java)
            eventually { bridge.receivedOf { it.command }.any { it.chunk?.last == true } }
            val parts = bridge.receivedOf { it.command }
            assertThat(parts).isNotEmpty()
            assertThat(parts.all { it.chunk != null }).isTrue()
            assertThat(parts.map { it.id }.distinct()).hasSize(1)
            assertThat(parts.first().chunk!!.index).isEqualTo(0)
            assertThat(parts.last().chunk!!.last).isTrue()
            assertThat(parts.last().chunk!!.total_bytes).isEqualTo(1_048_577L)
            assertThat(client.health.value.state).isEqualTo(BridgeState.UP)
        } finally {
            client.stop()
        }
    }

    @Test
    fun pendingCommandGetsConnectionLostWhenTheBridgeDies() = runBridgeTest {
        val bridge = FakeBridge().apply { commandAnswer = { null } }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val pending = async {
                client.sendCommand(Command.Kind.KIND_PROBE, ByteString.EMPTY, 5_000L, readOnly = true)
            }
            eventually { bridge.received.any { it.command != null } }
            bridge.kill()
            assertThat(pending.await()).isEqualTo(BridgeReply.Unknown(BridgeReplyReasons.CONNECTION_LOST))
        } finally {
            client.stop()
        }
    }

    @Test
    fun writeGetsItsResultByTransaction() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val reply = client.sendWrite(WriteRequest(txn_id = 42L, action_id = "block_2g", efs_path = "/nv/test"), 0L)
            val result = (reply as BridgeReply.Answered<WriteResult>).value
            assertThat(result.txn_id).isEqualTo(42L)
            assertThat(result.status).isEqualTo(WriteResult.Status.STATUS_REFUSED_ALLOWLIST)
        } finally {
            client.stop()
        }
    }

    @Test
    fun writeWithoutTransactionIsNotSent() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val reply = client.sendWrite(WriteRequest(txn_id = 0L, action_id = "block_2g"), 0L)
            assertThat(reply).isEqualTo(BridgeReply.NotSent(BridgeReplyReasons.NO_TXN))
            assertThat(bridge.received.none { it.write_request != null }).isTrue()
        } finally {
            client.stop()
        }
    }

    @Test
    fun secondWriteOfAPendingTransactionIsNotSent() = runBridgeTest {
        val bridge = FakeBridge().apply { writeAnswer = { null } }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val first = async { client.sendWrite(WriteRequest(txn_id = 7L, action_id = "block_2g"), 2_000L) }
            eventually { bridge.received.any { it.write_request != null } }
            val second = client.sendWrite(WriteRequest(txn_id = 7L, action_id = "block_2g"), 2_000L)
            assertThat(second).isEqualTo(BridgeReply.NotSent(BridgeReplyReasons.TXN_PENDING))
            bridge.kill()
            // The first write went out but no answer came: its effect is unknown.
            assertThat(first.await()).isEqualTo(BridgeReply.Unknown(BridgeReplyReasons.CONNECTION_LOST))
        } finally {
            client.stop()
        }
    }

    @Test
    fun restoreAllGetsTheReportWithItsRequestId() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val reply = client.sendRestoreAll(0L)
            val report = (reply as BridgeReply.Answered<RestoreReport>).value
            val sent = bridge.receivedOf { it.restore_all }.single()
            assertThat(report.request_id).isEqualTo(sent.request_id)
            assertThat(sent.request_id).isNotEqualTo(0L)
        } finally {
            client.stop()
        }
    }
}
