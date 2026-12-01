package dev.nightjar.mast.backend.bridgeclient.command

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import nightjar.contract.v1.CommandResult

/**
 * Maps bridge answers to the shared [CommandOutcome].
 *
 * Unknown never reads as success: an unknown status, a lost answer or an unknown refusal code
 * maps to a failure, a timeout or [RefuseReason.NOT_AVAILABLE].
 */
internal object CommandOutcomes {

    /**
     * Maps the answer of one command.
     *
     * @param changesState True for a command that can change state. A lost answer to such a
     *   command maps to [CommandOutcome.Timeout] (effect unknown), never to a failure that could
     *   read as "nothing changed".
     */
    fun fromReply(reply: BridgeReply<CommandResult>, changesState: Boolean): CommandOutcome = when (reply) {
        is BridgeReply.Answered -> fromResult(reply.value)
        is BridgeReply.NotSent -> fromNotSent(reply.reason)
        is BridgeReply.Unknown -> when {
            changesState || reply.reason == BridgeReplyReasons.TIMEOUT -> CommandOutcome.Timeout
            else -> CommandOutcome.Failed(reply.reason)
        }
    }

    /** Maps one `CommandResult`. */
    fun fromResult(result: CommandResult): CommandOutcome {
        val code = BridgeClient.sanitizeCode(result.error_code)
        return when (result.status) {
            CommandResult.Status.STATUS_OK -> CommandOutcome.Success(result.payload.toByteArray())
            CommandResult.Status.STATUS_TIMEOUT -> CommandOutcome.Timeout
            CommandResult.Status.STATUS_UNSUPPORTED -> CommandOutcome.Unsupported
            CommandResult.Status.STATUS_REFUSED -> CommandOutcome.Refused(refuseReason(code), code)
            CommandResult.Status.STATUS_ERROR -> CommandOutcome.Failed(code)
            CommandResult.Status.STATUS_UNSPECIFIED -> CommandOutcome.Failed(UNKNOWN_STATUS)
        }
    }

    /** Maps a request that did not go to the bridge. */
    fun fromNotSent(reason: String): CommandOutcome = when (reason) {
        BridgeReplyReasons.NOT_CONNECTED,
        BridgeReplyReasons.QUEUE_FULL,
        BridgeReplyReasons.TOO_MANY_PENDING,
        -> CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, reason)
        BridgeReplyReasons.UNKNOWN_KIND -> CommandOutcome.Unsupported
        else -> CommandOutcome.Failed(reason)
    }

    /**
     * Maps a bridge refusal code to the shared reason. A code that this client does not know
     * maps to [RefuseReason.NOT_AVAILABLE].
     */
    fun refuseReason(code: String): RefuseReason = when {
        code.contains("never_touch") -> RefuseReason.NEVER_TOUCH
        code.contains("allowlist") || code.contains("allow_list") || code.contains("not_allowed") ->
            RefuseReason.NOT_ALLOW_LISTED
        code.contains("prev_mismatch") -> RefuseReason.PREV_MISMATCH
        code.contains("rate_limit") -> RefuseReason.RATE_LIMITED
        code.contains("txn") -> RefuseReason.NO_TXN
        else -> RefuseReason.NOT_AVAILABLE
    }

    /** Detail of a result with an unknown status. */
    const val UNKNOWN_STATUS: String = "unknown_status"
}
