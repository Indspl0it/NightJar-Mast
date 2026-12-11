package dev.nightjar.mast.app.wiring.logupload

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.bridge.BridgePackageEnable
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.enforcement.actions.support.PackageChange
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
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

@OptIn(ExperimentalCoroutinesApi::class)
class PackageChangeThroughBridgeTest {
    private class FakeRequests : BridgeRequests {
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
            return BridgeReply.Answered(SystemCommandResult(status = ExtStatus.EXT_STATUS_OK))
        }
    }

    private class FakeShell : BridgeLauncher.RootShell {
        val scripts = mutableListOf<String>()
        override fun run(script: String, timeoutMs: Long): BridgeLauncher.ShellResult {
            scripts += script
            return BridgeLauncher.ShellResult(0, "")
        }
    }

    private val requests = FakeRequests()
    private val shell = FakeShell()
    private val sender = BridgePackageEnable({ requests })

    private fun device(scheduler: TestCoroutineScheduler) =
        RootLogUploadDevice(shell, StandardTestDispatcher(scheduler), sender)

    @Test
    fun `a log uploader disable goes to the bridge and never to the shell`() = runTest {
        assertThat(device(testScheduler).setPackageEnabled("com.example.uploader", enabled = false)).isEqualTo(PackageChange.DONE)

        val change = requests.sent.single().package_enable!!
        assertThat(change.action).isEqualTo(SystemCommand.PackageEnable.Action.ACTION_DISABLE_LOG_UPLOADER)
        assertThat(change.package_name).isEqualTo("com.example.uploader")
        assertThat(requests.sent.single().txn_id).isNotEqualTo(0L)
        assertThat(shell.scripts).isEmpty()
    }

    @Test
    fun `an enable goes to the bridge and each change gets a new number`() = runTest {
        val device = device(testScheduler)

        assertThat(device.setPackageEnabled("com.example.uploader", enabled = true)).isEqualTo(PackageChange.DONE)
        assertThat(device.setPackageEnabled("com.example.uploader", enabled = false)).isEqualTo(PackageChange.DONE)

        assertThat(requests.sent.first().package_enable!!.action)
            .isEqualTo(SystemCommand.PackageEnable.Action.ACTION_ENABLE)
        assertThat(requests.sent.map { it.txn_id }.distinct()).hasSize(2)
        assertThat(shell.scripts).isEmpty()
    }

    @Test
    fun `an unsafe package name never reaches the bridge`() = runTest {
        assertThat(device(testScheduler).setPackageEnabled("bad name", enabled = false)).isEqualTo(PackageChange.FAILED)
        assertThat(requests.sent).isEmpty()
    }

    @Test
    fun `a carrier app disable names the carrier privileged action`() = runTest {
        assertThat(
            sender.setEnabled(
                "com.example.carrier",
                enabled = false,
                disableAction = SystemCommand.PackageEnable.Action.ACTION_DISABLE_CARRIER_PRIVILEGED,
            ),
        ).isEqualTo(PackageChange.DONE)

        val change = requests.sent.single().package_enable!!
        assertThat(change.action).isEqualTo(SystemCommand.PackageEnable.Action.ACTION_DISABLE_CARRIER_PRIVILEGED)
    }
}
