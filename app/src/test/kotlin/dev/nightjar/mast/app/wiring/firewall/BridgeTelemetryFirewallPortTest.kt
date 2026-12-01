package dev.nightjar.mast.app.wiring.firewall

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.telemetry_firewall.FirewallChange
import dev.nightjar.mast.enforcement.actions.telemetry_firewall.FirewallRead
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.FirewallCommand
import nightjar.contract.v1.FirewallResult
import nightjar.contract.v1.FirewallRule
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import org.junit.Test

class BridgeTelemetryFirewallPortTest {
    /** The bridge side of the firewall message: it records each command and gives [answer]. */
    private class FakeRequests(var answer: BridgeReply<FirewallResult>) : BridgeRequests {
        val sent = mutableListOf<FirewallCommand>()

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

        override suspend fun sendFirewall(command: FirewallCommand, timeoutMs: Long): BridgeReply<FirewallResult> {
            sent += command
            return answer
        }
    }

    private fun block(uid: Int) =
        FirewallRule(uid = uid, network = FirewallRule.Network.NETWORK_ANY, action = FirewallRule.Action.ACTION_BLOCK)

    private fun result(status: ExtStatus, code: String = "", vararg uids: Int, attached: Boolean = true) = FirewallResult(
        request_id = 1L,
        version = 1,
        status = status,
        error_code = code,
        rules = uids.map(::block),
        attached = attached,
    )

    @Test
    fun `replace sends sorted block rules for every network in the transaction`() = runTest {
        val requests = FakeRequests(BridgeReply.Answered(result(ExtStatus.EXT_STATUS_OK, "", 10_123, 10_456)))
        val port = BridgeTelemetryFirewallPort(BridgeCommands(requests))

        val change = port.replace(setOf(10_456, 10_123), TxnId(42))

        assertThat(change).isEqualTo(FirewallChange.Done(setOf(10_123, 10_456)))
        val sent = requests.sent.single()
        assertThat(sent.op).isEqualTo(FirewallCommand.Op.OP_REPLACE)
        assertThat(sent.txn_id).isEqualTo(42L)
        assertThat(sent.rules).containsExactly(block(10_123), block(10_456)).inOrder()
    }

    @Test
    fun `list and clear send their ops`() = runTest {
        val requests = FakeRequests(BridgeReply.Answered(result(ExtStatus.EXT_STATUS_OK)))
        val port = BridgeTelemetryFirewallPort(BridgeCommands(requests))

        assertThat(port.list()).isEqualTo(FirewallRead.Rules(emptySet(), attached = true))
        assertThat(port.clear(TxnId(5))).isEqualTo(FirewallChange.Done(emptySet()))

        assertThat(requests.sent.map { it.op })
            .containsExactly(FirewallCommand.Op.OP_LIST, FirewallCommand.Op.OP_CLEAR).inOrder()
        assertThat(requests.sent[1].txn_id).isEqualTo(5L)
    }

    @Test
    fun `too many uids are not sent`() = runTest {
        val requests = FakeRequests(BridgeReply.Answered(result(ExtStatus.EXT_STATUS_OK)))
        val port = BridgeTelemetryFirewallPort(BridgeCommands(requests))

        val change = port.replace((10_000 until 10_129).toSet(), TxnId(1))

        assertThat(change).isInstanceOf(FirewallChange.Refused::class.java)
        assertThat(requests.sent).isEmpty()
    }

    @Test
    fun `a missing boot module reads as needs module`() {
        val answer = result(ExtStatus.EXT_STATUS_UNSUPPORTED, BridgeTelemetryFirewallPort.NEEDS_MODULE)

        assertThat(BridgeTelemetryFirewallPort.readOf(answer)).isEqualTo(FirewallRead.NeedsModule)
        assertThat(BridgeTelemetryFirewallPort.changeOf(BridgeReply.Answered(answer)))
            .isEqualTo(FirewallChange.NeedsModule)
    }

    @Test
    fun `refusals change nothing and keep the bridge code`() {
        val refused = result(ExtStatus.EXT_STATUS_REFUSED, "refused")
        val notSent = BridgeReply.NotSent(BridgeReplyReasons.QUEUE_FULL)

        assertThat(BridgeTelemetryFirewallPort.changeOf(BridgeReply.Answered(refused)))
            .isEqualTo(FirewallChange.Refused("refused"))
        assertThat(BridgeTelemetryFirewallPort.changeOf(notSent))
            .isEqualTo(FirewallChange.Refused(BridgeReplyReasons.QUEUE_FULL))
    }

    @Test
    fun `errors and lost answers leave the rules unknown`() {
        val error = result(ExtStatus.EXT_STATUS_ERROR, "readback_mismatch", 10_123)

        assertThat(BridgeTelemetryFirewallPort.changeOf(BridgeReply.Answered(error)))
            .isEqualTo(FirewallChange.Failed("readback_mismatch"))
        assertThat(BridgeTelemetryFirewallPort.changeOf(BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT)))
            .isEqualTo(FirewallChange.Failed(BridgeReplyReasons.TIMEOUT))
        assertThat(BridgeTelemetryFirewallPort.readOf(error)).isEqualTo(FirewallRead.Failed("readback_mismatch"))
    }

    @Test
    fun `only block rules for every network count as rules in force`() {
        val mixed = FirewallResult(
            status = ExtStatus.EXT_STATUS_OK,
            rules = listOf(
                block(10_123),
                FirewallRule(uid = 10_456, network = FirewallRule.Network.NETWORK_WIFI, action = FirewallRule.Action.ACTION_BLOCK),
                FirewallRule(uid = 10_789, network = FirewallRule.Network.NETWORK_ANY, action = FirewallRule.Action.ACTION_ALLOW),
            ),
        )

        assertThat(BridgeTelemetryFirewallPort.readOf(mixed)).isEqualTo(FirewallRead.Rules(setOf(10_123), attached = false))
    }

    @Test
    fun `an empty error code falls back to the status name`() {
        val busy = result(ExtStatus.EXT_STATUS_BUSY)

        assertThat(BridgeTelemetryFirewallPort.changeOf(BridgeReply.Answered(busy)))
            .isEqualTo(FirewallChange.Refused("ext_status_busy"))
    }
}
