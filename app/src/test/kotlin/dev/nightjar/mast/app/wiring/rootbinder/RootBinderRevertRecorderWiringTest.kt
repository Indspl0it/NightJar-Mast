package dev.nightjar.mast.app.wiring.rootbinder

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.JournalMirror
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Test
import javax.inject.Provider

class RootBinderRevertRecorderWiringTest {
    private class Requests(var reply: BridgeReply<CommandResult>) : BridgeRequests {
        val synced = mutableListOf<JournalMirror>()

        override suspend fun sendCommand(
            kind: Command.Kind,
            payload: ByteString,
            timeoutMs: Long,
            readOnly: Boolean,
        ): BridgeReply<CommandResult> {
            if (kind == Command.Kind.KIND_JOURNAL_SYNC) synced += JournalMirror.ADAPTER.decode(payload)
            return reply
        }

        override suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult> =
            BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

        override suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport> =
            BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)
    }

    private val ok = BridgeReply.Answered(CommandResult(id = 1L, status = CommandResult.Status.STATUS_OK))
    private val requests = Requests(ok)
    private val recorder = RootBinderWiringModule.rootBinderRevertRecorder(Provider { BridgeCommands(requests) })

    @Test
    fun `the record carries the old value, the new value and no SIM key`() = runTest {
        val revert = byteArrayOf(1, 2, 3)
        val applied = byteArrayOf(4, 5)

        recorder.record("rootbinder:nettype:0:1", revert, applied)

        val entry = requests.synced.single().entries.single()
        assertThat(entry.target).isEqualTo("rootbinder:nettype:0:1")
        assertThat(entry.prev_bytes).isEqualTo(revert.toByteString())
        assertThat(entry.new_bytes).isEqualTo(applied.toByteString())
        assertThat(entry.sim_key).isEmpty()
        assertThat(entry.state).isEqualTo(EnforcementEvent.Phase.PHASE_APPLIED)
    }

    @Test
    fun `a record that the bridge does not keep throws, so the invoker refuses the change`() = runTest {
        requests.reply = BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        val failure = runCatching { recorder.record("rootbinder:toggle:4:0", byteArrayOf(1), byteArrayOf(2)) }

        assertThat(failure.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
    }
}
