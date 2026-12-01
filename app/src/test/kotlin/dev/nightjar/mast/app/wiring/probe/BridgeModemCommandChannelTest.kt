package dev.nightjar.mast.app.wiring.probe

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.provider.ModemCommand
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CapturePayload
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.MaskPayload
import nightjar.contract.v1.PartitionPayload
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import org.junit.Test
import kotlin.time.Duration.Companion.seconds
import nightjar.contract.v1.MaskSet as BridgeMaskSet

class BridgeModemCommandChannelTest {
    private class FakeRequests(private val status: CommandResult.Status = CommandResult.Status.STATUS_OK) : BridgeRequests {
        val sent = mutableListOf<Pair<Command.Kind, ByteString>>()
        val readOnlyFlags = mutableListOf<Boolean>()

        override suspend fun sendCommand(
            kind: Command.Kind,
            payload: ByteString,
            timeoutMs: Long,
            readOnly: Boolean,
        ): BridgeReply<CommandResult> {
            sent += kind to payload
            readOnlyFlags += readOnly
            return BridgeReply.Answered(CommandResult(status = status))
        }

        override suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult> =
            BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        override suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport> =
            BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
    }

    private fun kotlinx.coroutines.test.TestScope.channel(requests: FakeRequests) =
        BridgeModemCommandChannel(BridgeCommands(requests), MutableStateFlow(BridgeHealth.INITIAL), backgroundScope)

    @Test
    fun aMaskSetGoesToTheBridgeAsAMaskApply() = runTest {
        val requests = FakeRequests()
        val outcome = channel(requests).execute(ModemCommand.ApplyMaskSet(MaskSet.BASELINE), 5.seconds)

        assertThat(outcome).isInstanceOf(CommandOutcome.Success::class.java)
        assertThat(requests.sent.single().first).isEqualTo(Command.Kind.KIND_MASK_APPLY)
        assertThat(MaskPayload.ADAPTER.decode(requests.sent.single().second).mask_set)
            .isEqualTo(BridgeMaskSet.MASK_SET_MINIMAL)
        assertThat(requests.readOnlyFlags.single()).isFalse()
    }

    @Test
    fun theMaskSetNamesMapToTheBridgeSets() {
        assertThat(BridgeModemCommandChannel.maskFor(MaskSet.BASELINE)).isEqualTo(BridgeMaskSet.MASK_SET_MINIMAL)
        assertThat(BridgeModemCommandChannel.maskFor(MaskSet.EXTENDED)).isEqualTo(BridgeMaskSet.MASK_SET_STANDARD)
        assertThat(BridgeModemCommandChannel.maskFor(MaskSet.CAPTURE)).isEqualTo(BridgeMaskSet.MASK_SET_RESEARCH)
        assertThat(BridgeModemCommandChannel.maskFor(MaskSet("research"))).isEqualTo(BridgeMaskSet.MASK_SET_RESEARCH)
        assertThat(BridgeModemCommandChannel.maskFor(MaskSet("nothing_like_it"))).isNull()
    }

    @Test
    fun aMaskSetWithNoBridgeSetIsUnsupportedAndNothingIsSent() = runTest {
        val requests = FakeRequests()
        val outcome = channel(requests).execute(ModemCommand.ApplyMaskSet(MaskSet("nothing_like_it")), 5.seconds)

        assertThat(outcome).isEqualTo(CommandOutcome.Unsupported)
        assertThat(requests.sent).isEmpty()
    }

    @Test
    fun restoreMasksGoesAsAMaskRestore() = runTest {
        val requests = FakeRequests()
        channel(requests).execute(ModemCommand.RestoreMasks, 5.seconds)

        assertThat(requests.sent.single().first).isEqualTo(Command.Kind.KIND_MASK_RESTORE)
    }

    @Test
    fun aCaptureStartSendsNoLimitsAndStopGoesAsACaptureStop() = runTest {
        val requests = FakeRequests()
        val channel = channel(requests)
        channel.execute(ModemCommand.StartCapture(90.seconds), 5.seconds)
        channel.execute(ModemCommand.StopCapture, 5.seconds)

        assertThat(requests.sent.map { it.first })
            .containsExactly(Command.Kind.KIND_CAPTURE_START, Command.Kind.KIND_CAPTURE_STOP).inOrder()
        val start = CapturePayload.ADAPTER.decode(requests.sent.first().second)
        assertThat(start.max_time_ms).isEqualTo(0)
        assertThat(start.max_bytes).isEqualTo(0L)
        assertThat(start.mask_set).isEqualTo(BridgeMaskSet.MASK_SET_RESEARCH)
    }

    @Test
    fun aPartitionBackupNamesEachPartitionAndStopsAtTheFirstFailure() = runTest {
        val ok = FakeRequests()
        channel(ok).execute(ModemCommand.PartitionBackup(listOf("modemst1", "fsg"), "/data/x"), 5.seconds)
        assertThat(ok.sent.map { it.first }).containsExactly(
            Command.Kind.KIND_PARTITION_BACKUP,
            Command.Kind.KIND_PARTITION_BACKUP,
        )
        assertThat(ok.sent.map { PartitionPayload.ADAPTER.decode(it.second).partition })
            .containsExactly("modemst1", "fsg").inOrder()

        val refused = FakeRequests(CommandResult.Status.STATUS_REFUSED)
        val outcome = channel(refused).execute(ModemCommand.PartitionBackup(listOf("modemst1", "fsg"), "/data/x"), 5.seconds)
        assertThat(outcome).isNotInstanceOf(CommandOutcome.Success::class.java)
        assertThat(refused.sent).hasSize(1)
    }

    @Test
    fun aBackupWithNoPartitionStartsTheWholeBackupList() = runTest {
        val requests = FakeRequests()
        channel(requests).execute(ModemCommand.PartitionBackup(emptyList(), "/data/x"), 5.seconds)

        assertThat(requests.sent.single().first).isEqualTo(Command.Kind.KIND_PARTITION_BACKUP)
        assertThat(PartitionPayload.ADAPTER.decode(requests.sent.single().second).partition).isEmpty()
    }
}
