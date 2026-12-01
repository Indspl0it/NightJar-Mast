package dev.nightjar.mast.app.wiring.firewall

import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.telemetry_firewall.FirewallChange
import dev.nightjar.mast.enforcement.actions.telemetry_firewall.FirewallRead
import dev.nightjar.mast.enforcement.actions.telemetry_firewall.TelemetryFirewallPort
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.FirewallResult
import nightjar.contract.v1.FirewallRule

/**
 * The telemetry firewall over the bridge firewall message.
 *
 * - A bridge answer `EXT_STATUS_UNSUPPORTED` with `needs_module` means the telemetry chain is not
 *   there and the bridge could not make it.
 * - A request that did not go out changed nothing: a change is refused.
 * - A request without an answer may have changed the rules: a change failed, and the action reads
 *   the rules again.
 * - Only block rules for every network count as rules in force; the bridge makes no other kind.
 */
class BridgeTelemetryFirewallPort(private val commands: BridgeCommands) : TelemetryFirewallPort {

    override suspend fun list(): FirewallRead = when (val reply = commands.firewallList()) {
        is BridgeReply.Answered -> readOf(reply.value)
        is BridgeReply.NotSent -> FirewallRead.Failed(reply.reason)
        is BridgeReply.Unknown -> FirewallRead.Failed(reply.reason)
    }

    override suspend fun replace(uids: Set<Int>, txn: TxnId): FirewallChange =
        changeOf(commands.firewallReplace(uids, txn.value))

    override suspend fun clear(txn: TxnId): FirewallChange = changeOf(commands.firewallClear(txn.value))

    companion object {
        /** The bridge error code when the telemetry chain is not there. */
        const val NEEDS_MODULE: String = "needs_module"

        /** The rules of a successful answer, or the failure. */
        fun readOf(result: FirewallResult): FirewallRead = when {
            result.status == ExtStatus.EXT_STATUS_OK -> FirewallRead.Rules(uidsOf(result), result.attached)
            isNeedsModule(result) -> FirewallRead.NeedsModule
            else -> FirewallRead.Failed(codeOf(result))
        }

        /** The change result of one bridge reply. */
        fun changeOf(reply: BridgeReply<FirewallResult>): FirewallChange = when (reply) {
            is BridgeReply.NotSent -> FirewallChange.Refused(reply.reason)
            is BridgeReply.Unknown -> FirewallChange.Failed(reply.reason)
            is BridgeReply.Answered -> {
                val result = reply.value
                when (result.status) {
                    ExtStatus.EXT_STATUS_OK -> FirewallChange.Done(uidsOf(result))
                    ExtStatus.EXT_STATUS_REFUSED,
                    ExtStatus.EXT_STATUS_BUSY,
                    -> FirewallChange.Refused(codeOf(result))
                    ExtStatus.EXT_STATUS_UNSUPPORTED ->
                        if (isNeedsModule(result)) FirewallChange.NeedsModule else FirewallChange.Refused(codeOf(result))
                    // An error or a time-out after the bridge started the change: the rules are
                    // not known, the action reads them again.
                    else -> FirewallChange.Failed(codeOf(result))
                }
            }
        }

        private fun isNeedsModule(result: FirewallResult): Boolean =
            result.status == ExtStatus.EXT_STATUS_UNSUPPORTED && result.error_code == NEEDS_MODULE

        private fun uidsOf(result: FirewallResult): Set<Int> = result.rules
            .filter {
                it.action == FirewallRule.Action.ACTION_BLOCK && it.network == FirewallRule.Network.NETWORK_ANY
            }
            .mapTo(LinkedHashSet()) { it.uid }

        /** The bridge error code, or the status name when the code is empty. Never caller text. */
        private fun codeOf(result: FirewallResult): String =
            result.error_code.take(MAX_CODE_CHARS).ifEmpty { result.status.name.lowercase() }

        private const val MAX_CODE_CHARS = 64
    }
}
