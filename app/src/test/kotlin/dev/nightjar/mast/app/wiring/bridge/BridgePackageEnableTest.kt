package dev.nightjar.mast.app.wiring.bridge

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.support.PackageChange
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.SystemCommand
import nightjar.contract.v1.SystemCommandResult
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import org.junit.Test

class BridgePackageEnableTest {
    private class FakeRequests(
        private val status: ExtStatus = ExtStatus.EXT_STATUS_OK,
        private val oldValueNotSaved: Boolean = false,
    ) : BridgeRequests {
        val sent = mutableListOf<SystemCommand>()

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

        override suspend fun sendSystemCommand(command: SystemCommand, timeoutMs: Long): BridgeReply<SystemCommandResult> {
            sent += command
            return BridgeReply.Answered(SystemCommandResult(status = status, old_value_not_saved = oldValueNotSaved))
        }
    }

    private val carrier = SystemCommand.PackageEnable.Action.ACTION_DISABLE_CARRIER_PRIVILEGED
    private val uploader = SystemCommand.PackageEnable.Action.ACTION_DISABLE_LOG_UPLOADER

    @Test
    fun everyDisableNamesItsActionAndKeepsItsChangeNumber() = runTest {
        val requests = FakeRequests()
        val sender = BridgePackageEnable({ requests })
        assertThat(sender.disable("com.example.carrier", carrier, TxnId(7L))).isEqualTo(PackageChange.DONE)
        assertThat(sender.disable("com.example.uploader", uploader, TxnId(8L))).isEqualTo(PackageChange.DONE)
        assertThat(requests.sent.map { it.package_enable!!.action }).containsExactly(carrier, uploader).inOrder()
        assertThat(requests.sent.map { it.txn_id }).containsExactly(7L, 8L).inOrder()
    }

    @Test
    fun aBridgeRefusalGivesFalse() = runTest {
        val requests = FakeRequests(ExtStatus.EXT_STATUS_REFUSED)
        val sender = BridgePackageEnable({ requests })
        assertThat(sender.enable("com.example.carrier", TxnId(2L)).done).isFalse()
        assertThat(requests.sent.single().package_enable!!.action)
            .isEqualTo(SystemCommand.PackageEnable.Action.ACTION_ENABLE)
    }

    @Test
    fun theOldValueNotSavedFlagOfTheAnswerIsPassedOn() = runTest {
        val requests = FakeRequests(oldValueNotSaved = true)
        val sender = BridgePackageEnable({ requests })
        assertThat(sender.disable("com.example.carrier", carrier, TxnId(4L)))
            .isEqualTo(PackageChange(done = true, oldValueNotSaved = true))
    }

    @Test
    fun anEnableActionIsNeverSentAsADisable() = runTest {
        val requests = FakeRequests()
        val sender = BridgePackageEnable({ requests })
        assertThat(sender.disable("p", SystemCommand.PackageEnable.Action.ACTION_ENABLE, TxnId(3L))).isEqualTo(PackageChange.FAILED)
        assertThat(requests.sent).isEmpty()
    }
}
