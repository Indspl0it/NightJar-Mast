package dev.nightjar.mast.app.wiring.module

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.bridge.module.BridgeModuleResult
import dev.nightjar.mast.bridge.module.RootProviderKind
import dev.nightjar.mast.bridge.module.ShellModuleBridge
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.SystemCommand
import nightjar.contract.v1.SystemCommandResult
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.junit.Test

class SystemCommandModuleBridgeTest {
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

    private val sha = "ab".repeat(32)
    private val ok = BridgeReply.Answered(SystemCommandResult(status = ExtStatus.EXT_STATUS_OK))

    private fun bridge(requests: FakeRequests, kind: RootProviderKind? = RootProviderKind.MAGISK) =
        SystemCommandModuleBridge({ requests }, { kind })

    @Test
    fun `install names the bare staged zip and the provider and gets a new change number`() {
        val requests = FakeRequests(ok)
        val bridge = bridge(requests, RootProviderKind.KERNEL_SU)

        assertThat(bridge.install(sha)).isEqualTo(BridgeModuleResult.Done)
        assertThat(bridge.install(sha)).isEqualTo(BridgeModuleResult.Done)

        val first = requests.sent.first()
        assertThat(first.module_install!!.staged_zip).isEqualTo("nightjar-mast.zip")
        assertThat(first.module_install!!.staged_zip).doesNotContain("/")
        assertThat(first.module_install!!.provider).isEqualTo(SystemCommand.RootProvider.ROOT_PROVIDER_KERNEL_SU)
        assertThat(first.txn_id).isNotEqualTo(0L)
        assertThat(requests.sent.map { it.txn_id }.distinct()).hasSize(2)
    }

    @Test
    fun `remove names the provider`() {
        val requests = FakeRequests(ok)

        assertThat(bridge(requests, RootProviderKind.APATCH).remove()).isEqualTo(BridgeModuleResult.Done)

        assertThat(requests.sent.single().module_remove!!.provider)
            .isEqualTo(SystemCommand.RootProvider.ROOT_PROVIDER_APATCH)
    }

    @Test
    fun `a bad hash or no root manager sends nothing`() {
        val requests = FakeRequests(ok)

        assertThat(bridge(requests).install("not a hash"))
            .isEqualTo(BridgeModuleResult.Refused(ShellModuleBridge.CODE_BAD_SHA))
        assertThat(bridge(requests, null).install(sha))
            .isEqualTo(BridgeModuleResult.Refused(ShellModuleBridge.CODE_NO_MANAGER))
        assertThat(bridge(requests, null).remove())
            .isEqualTo(BridgeModuleResult.Refused(ShellModuleBridge.CODE_NO_MANAGER))
        assertThat(requests.sent).isEmpty()
    }

    @Test
    fun `the bridge answers map to the module results`() {
        fun answer(status: ExtStatus, code: String = "", out: String = "") = SystemCommandResult(
            status = status,
            error_code = code,
            stdout = out.encodeUtf8(),
        )

        assertThat(SystemCommandModuleBridge.answerOf(BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)))
            .isEqualTo(BridgeModuleResult.Unavailable)
        assertThat(SystemCommandModuleBridge.answerOf(BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT)))
            .isEqualTo(BridgeModuleResult.Unavailable)
        assertThat(
            SystemCommandModuleBridge.answerOf(
                BridgeReply.Answered(answer(ExtStatus.EXT_STATUS_REFUSED, "invalid_staged_zip")),
            ),
        ).isEqualTo(BridgeModuleResult.Refused("invalid_staged_zip"))
        assertThat(
            SystemCommandModuleBridge.answerOf(BridgeReply.Answered(answer(ExtStatus.EXT_STATUS_ERROR, out = "boom"))),
        ).isEqualTo(BridgeModuleResult.Failed("boom"))
        assertThat(
            SystemCommandModuleBridge.answerOf(BridgeReply.Answered(answer(ExtStatus.EXT_STATUS_UNSUPPORTED))),
        ).isEqualTo(BridgeModuleResult.Unavailable)
    }
}
