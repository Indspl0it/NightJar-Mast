package dev.nightjar.mast.backend.bridgeclient.command

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import nightjar.contract.v1.CommandResult
import okio.ByteString.Companion.toByteString
import org.junit.Test

class CommandOutcomesTest {

    private fun result(status: CommandResult.Status, code: String = "", payload: ByteArray = ByteArray(0)) =
        CommandResult(id = 3L, status = status, error_code = code, payload = payload.toByteString())

    @Test
    fun eachStatusMapsToItsOutcome() {
        assertThat(CommandOutcomes.fromResult(result(CommandResult.Status.STATUS_OK, payload = byteArrayOf(4))))
            .isEqualTo(CommandOutcome.Success(byteArrayOf(4)))
        assertThat(CommandOutcomes.fromResult(result(CommandResult.Status.STATUS_TIMEOUT)))
            .isEqualTo(CommandOutcome.Timeout)
        assertThat(CommandOutcomes.fromResult(result(CommandResult.Status.STATUS_UNSUPPORTED)))
            .isEqualTo(CommandOutcome.Unsupported)
        assertThat(CommandOutcomes.fromResult(result(CommandResult.Status.STATUS_ERROR, "efs_io")))
            .isEqualTo(CommandOutcome.Failed("efs_io"))
        assertThat(CommandOutcomes.fromResult(result(CommandResult.Status.STATUS_REFUSED, "read_only")))
            .isEqualTo(CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, "read_only"))
    }

    @Test
    fun unknownStatusIsNeverSuccess() {
        assertThat(CommandOutcomes.fromResult(result(CommandResult.Status.STATUS_UNSPECIFIED)))
            .isEqualTo(CommandOutcome.Failed(CommandOutcomes.UNKNOWN_STATUS))
    }

    @Test
    fun refusalCodesMapToSharedReasons() {
        assertThat(CommandOutcomes.refuseReason("path_not_allowed")).isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        assertThat(CommandOutcomes.refuseReason("refused_allowlist")).isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        assertThat(CommandOutcomes.refuseReason("never_touch")).isEqualTo(RefuseReason.NEVER_TOUCH)
        assertThat(CommandOutcomes.refuseReason("setup_incomplete")).isEqualTo(RefuseReason.NOT_AVAILABLE)
        assertThat(CommandOutcomes.refuseReason("busy")).isEqualTo(RefuseReason.NOT_AVAILABLE)
        assertThat(CommandOutcomes.refuseReason("something_new")).isEqualTo(RefuseReason.NOT_AVAILABLE)
    }

    @Test
    fun bridgeCodesAreSanitized() {
        val outcome = CommandOutcomes.fromResult(result(CommandResult.Status.STATUS_ERROR, "IO Error: 5"))
        assertThat(outcome).isEqualTo(CommandOutcome.Failed("ioerror5"))
    }

    @Test
    fun repliesWithoutAnAnswerMapSafely() {
        assertThat(CommandOutcomes.fromReply(BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT), changesState = false))
            .isEqualTo(CommandOutcome.Timeout)
        assertThat(
            CommandOutcomes.fromReply(BridgeReply.Unknown(BridgeReplyReasons.CONNECTION_LOST), changesState = false),
        ).isEqualTo(CommandOutcome.Failed(BridgeReplyReasons.CONNECTION_LOST))
        assertThat(CommandOutcomes.fromReply(BridgeReply.NotSent(BridgeReplyReasons.QUEUE_FULL), changesState = true))
            .isEqualTo(CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, BridgeReplyReasons.QUEUE_FULL))
        assertThat(CommandOutcomes.fromReply(BridgeReply.NotSent(BridgeReplyReasons.UNKNOWN_KIND), changesState = true))
            .isEqualTo(CommandOutcome.Unsupported)
        assertThat(
            CommandOutcomes.fromReply(BridgeReply.NotSent(BridgeReplyReasons.FRAME_TOO_LARGE), changesState = false),
        ).isEqualTo(CommandOutcome.Failed(BridgeReplyReasons.FRAME_TOO_LARGE))
    }

    @Test
    fun lostAnswerToAStateChangingCommandIsTimeoutNeverFailed() {
        assertThat(
            CommandOutcomes.fromReply(BridgeReply.Unknown(BridgeReplyReasons.CONNECTION_LOST), changesState = true),
        ).isEqualTo(CommandOutcome.Timeout)
    }
}
