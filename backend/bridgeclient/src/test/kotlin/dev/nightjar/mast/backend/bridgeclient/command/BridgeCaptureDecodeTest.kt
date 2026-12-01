package dev.nightjar.mast.backend.bridgeclient.command

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.dal.api.model.CommandOutcome
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.DecodeCapturePayload
import nightjar.contract.v1.DecodeCaptureResult
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import org.junit.Test

class BridgeCaptureDecodeTest {
    private class Sent(val kind: Command.Kind, val payload: ByteString, val readOnly: Boolean)

    private class Requests(private val result: CommandResult) : BridgeRequests {
        val sent = mutableListOf<Sent>()

        override suspend fun sendCommand(
            kind: Command.Kind,
            payload: ByteString,
            timeoutMs: Long,
            readOnly: Boolean,
        ): BridgeReply<CommandResult> {
            sent += Sent(kind, payload, readOnly)
            return BridgeReply.Answered(result)
        }

        override suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult> =
            error("not used")

        override suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport> = error("not used")
    }

    private val path = "/data/user/0/dev.nightjar.mast/no_backup/replay_decode/a.qmdl"

    @Test
    fun theDecodeCommandCarriesThePathAndTheLimitAndAnswersTheResult() = runTest {
        val reply = DecodeCaptureResult(
            output_path = "$path.events",
            frames = 10,
            dropped_frames = 1,
            records = 9,
            events = 7,
            truncated = true,
        )
        val requests = Requests(
            CommandResult(id = 1L, status = CommandResult.Status.STATUS_OK, payload = DecodeCaptureResult.ADAPTER.encodeByteString(reply)),
        )

        val outcome = BridgeCommands(requests).decodeCapture(path, maxEvents = 500)

        val sent = requests.sent.single()
        assertThat(sent.kind).isEqualTo(Command.Kind.KIND_DECODE_CAPTURE)
        // The bridge counts the decode as a state change, so it must not go out as a read.
        assertThat(sent.readOnly).isFalse()
        assertThat(DecodeCapturePayload.ADAPTER.decode(sent.payload)).isEqualTo(DecodeCapturePayload(input_path = path, max_events = 500))
        assertThat(BridgeCaptureDecode.of(outcome)).isEqualTo(BridgeCaptureDecode("$path.events", 10, 1, 9, 7, true))
    }

    @Test
    fun aBadArgumentSendsNothing() = runTest {
        val requests = Requests(CommandResult(id = 1L, status = CommandResult.Status.STATUS_OK))
        val commands = BridgeCommands(requests)

        assertThat(commands.decodeCapture("")).isInstanceOf(CommandOutcome.Failed::class.java)
        assertThat(commands.decodeCapture(path, maxEvents = -1)).isInstanceOf(CommandOutcome.Failed::class.java)
        assertThat(requests.sent).isEmpty()
    }

    @Test
    fun anOutcomeThatIsNotASuccessOrAnEmptyResultGivesNothing() {
        assertThat(BridgeCaptureDecode.of(CommandOutcome.Timeout)).isNull()
        assertThat(BridgeCaptureDecode.of(CommandOutcome.Success(ByteArray(0)))).isNull()
        assertThat(BridgeCaptureDecode.of(CommandOutcome.Success(byteArrayOf(0x0A, 0x7F)))).isNull()
    }
}
