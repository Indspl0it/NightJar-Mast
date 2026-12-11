package dev.nightjar.mast.app.wiring.radioactions

import android.provider.Settings
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BridgeAirplaneModePortTest {
    private class FakeRequests(var reply: BridgeReply<SystemCommandResult>) : BridgeRequests {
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

        override suspend fun sendSystemCommand(
            command: SystemCommand,
            timeoutMs: Long,
        ): BridgeReply<SystemCommandResult> {
            sent += command
            return reply
        }
    }

    private val resolver = RuntimeEnvironment.getApplication().contentResolver
    private val ok = BridgeReply.Answered(SystemCommandResult(status = ExtStatus.EXT_STATUS_OK))

    private class FakeShell(var exitCode: Int = 0) : BridgeLauncher.RootShell {
        val scripts = mutableListOf<String>()

        override fun run(script: String, timeoutMs: Long): BridgeLauncher.ShellResult {
            scripts += script
            return BridgeLauncher.ShellResult(exitCode, "")
        }
    }

    private val shell = FakeShell()

    private fun port(requests: FakeRequests, scheduler: TestCoroutineScheduler) =
        BridgeAirplaneModePort({ requests }, shell, resolver, StandardTestDispatcher(scheduler))

    @Test
    fun `a change goes to the bridge as an airplane mode command with a new number`() = runTest {
        val requests = FakeRequests(ok)
        val port = port(requests, testScheduler)

        assertThat(port.set(true)).isInstanceOf(ControlResult.Done::class.java)
        assertThat(port.set(false)).isInstanceOf(ControlResult.Done::class.java)

        assertThat(requests.sent.map { it.airplane_mode!!.on }).containsExactly(true, false).inOrder()
        assertThat(requests.sent.map { it.txn_id }.distinct()).hasSize(2)
        assertThat(requests.sent.first().txn_id).isNotEqualTo(0L)
        assertThat(shell.scripts).isEmpty()
    }

    @Test
    fun `a bridge that is not connected gives the fixed root command`() = runTest {
        val requests = FakeRequests(BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED))
        val port = port(requests, testScheduler)

        assertThat(port.set(true)).isInstanceOf(ControlResult.Done::class.java)
        assertThat(port.set(false)).isInstanceOf(ControlResult.Done::class.java)

        assertThat(shell.scripts).containsExactly(
            BridgeAirplaneModePort.ENABLE_SCRIPT,
            BridgeAirplaneModePort.DISABLE_SCRIPT,
        ).inOrder()
    }

    @Test
    fun `the root fallback reports a missing root shell and a failed command`() = runTest {
        val requests = FakeRequests(BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED))
        val port = port(requests, testScheduler)

        shell.exitCode = -1
        assertThat(port.set(true)).isInstanceOf(ControlResult.Refused::class.java)
        shell.exitCode = 1
        assertThat(port.set(true)).isInstanceOf(ControlResult.Failed::class.java)
    }

    @Test
    fun `an answer from the bridge never runs the root command`() = runTest {
        val port = port(FakeRequests(BridgeReply.Answered(SystemCommandResult(status = ExtStatus.EXT_STATUS_REFUSED))), testScheduler)

        assertThat(port.set(true)).isInstanceOf(ControlResult.Refused::class.java)
        assertThat(shell.scripts).isEmpty()
    }

    @Test
    fun `the read uses the global setting`() = runTest {
        val port = port(FakeRequests(ok), testScheduler)

        Settings.Global.putInt(resolver, Settings.Global.AIRPLANE_MODE_ON, 1)
        val on = async { port.isOn() }
        testScheduler.advanceUntilIdle()
        assertThat(on.await()).isTrue()

        Settings.Global.putInt(resolver, Settings.Global.AIRPLANE_MODE_ON, 0)
        val off = async { port.isOn() }
        testScheduler.advanceUntilIdle()
        assertThat(off.await()).isFalse()
    }

    @Test
    fun `the bridge answers map to control results`() {
        val refused = BridgeReply.Answered(SystemCommandResult(status = ExtStatus.EXT_STATUS_REFUSED, error_code = "x"))
        val failed = BridgeReply.Answered(SystemCommandResult(status = ExtStatus.EXT_STATUS_ERROR, error_code = "y"))

        assertThat(BridgeAirplaneModePort.resultOf(BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)))
            .isEqualTo(ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "the bridge is not connected"))
        assertThat(BridgeAirplaneModePort.resultOf(BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT)))
            .isInstanceOf(ControlResult.Failed::class.java)
        assertThat(BridgeAirplaneModePort.resultOf(refused)).isInstanceOf(ControlResult.Refused::class.java)
        assertThat(BridgeAirplaneModePort.resultOf(failed)).isInstanceOf(ControlResult.Failed::class.java)
    }
}
