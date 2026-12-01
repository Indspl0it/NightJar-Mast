package dev.nightjar.mast.backend.bridgeclient.command

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CapturePayload
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.EfsPathPayload
import nightjar.contract.v1.MaskPayload
import nightjar.contract.v1.MaskSet
import nightjar.contract.v1.PartitionPayload
import nightjar.contract.v1.ProbeReport
import nightjar.contract.v1.QmiRequestPayload
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Test

class BridgeCommandsTest {

    /** Records each request and answers with [answer]. */
    private class RecordingRequests(
        var answer: (Command.Kind) -> BridgeReply<CommandResult> = {
            BridgeReply.Answered(CommandResult(id = 1L, status = CommandResult.Status.STATUS_OK))
        },
    ) : BridgeRequests {
        data class Sent(val kind: Command.Kind, val payload: ByteString, val timeoutMs: Long, val readOnly: Boolean)

        val sent = mutableListOf<Sent>()
        val writes = mutableListOf<WriteRequest>()
        var restores = 0

        override suspend fun sendCommand(
            kind: Command.Kind,
            payload: ByteString,
            timeoutMs: Long,
            readOnly: Boolean,
        ): BridgeReply<CommandResult> {
            sent.add(Sent(kind, payload, timeoutMs, readOnly))
            return answer(kind)
        }

        override suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult> {
            writes.add(request)
            val result = WriteResult(txn_id = request.txn_id, status = WriteResult.Status.STATUS_WRITTEN)
            return BridgeReply.Answered(result)
        }

        override suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport> {
            restores++
            return BridgeReply.Answered(RestoreReport(request_id = 1L))
        }
    }

    @Test
    fun readCommandsGoOutReadOnlyWithoutPayload() = runTest {
        val requests = RecordingRequests()
        val commands = BridgeCommands(requests)
        commands.verno()
        commands.extBuildId()
        commands.probe()
        commands.remoteprocState()
        commands.socketAudit()
        commands.networkTypeGet()
        commands.ringStats()
        assertThat(requests.sent.map { it.kind }).containsExactly(
            Command.Kind.KIND_VERNO,
            Command.Kind.KIND_EXT_BUILD_ID,
            Command.Kind.KIND_PROBE,
            Command.Kind.KIND_REMOTEPROC_STATE,
            Command.Kind.KIND_SOCKET_AUDIT,
            Command.Kind.KIND_NETWORK_TYPE_GET,
            Command.Kind.KIND_RING_STATS,
        ).inOrder()
        assertThat(requests.sent.all { it.readOnly && it.payload == ByteString.EMPTY }).isTrue()
    }

    @Test
    fun stateChangingCommandsGoOutWithoutReadOnly() = runTest {
        val requests = RecordingRequests()
        val commands = BridgeCommands(requests)
        commands.applyMask(MaskSet.MASK_SET_STANDARD)
        commands.restoreMask()
        commands.startCapture(MaskSet.MASK_SET_RESEARCH, maxTimeMs = 30_000, maxBytes = 1_000_000L)
        commands.stopCapture()
        commands.partitionBackup("modemst1")
        commands.shutdownBridge()
        assertThat(requests.sent.none { it.readOnly }).isTrue()
        assertThat(requests.sent.map { it.kind }).containsExactly(
            Command.Kind.KIND_MASK_APPLY,
            Command.Kind.KIND_MASK_RESTORE,
            Command.Kind.KIND_CAPTURE_START,
            Command.Kind.KIND_CAPTURE_STOP,
            Command.Kind.KIND_PARTITION_BACKUP,
            Command.Kind.KIND_SHUTDOWN,
        ).inOrder()
        assertThat(MaskPayload.ADAPTER.decode(requests.sent[0].payload).mask_set).isEqualTo(MaskSet.MASK_SET_STANDARD)
        val capture = CapturePayload.ADAPTER.decode(requests.sent[2].payload)
        assertThat(capture.max_time_ms).isEqualTo(30_000)
        assertThat(capture.max_bytes).isEqualTo(1_000_000L)
        assertThat(PartitionPayload.ADAPTER.decode(requests.sent[4].payload).partition).isEqualTo("modemst1")
    }

    @Test
    fun theBackupStartChangesStateAndTheStatusOnlyReadsBothWithAnEmptyName() = runTest {
        val requests = RecordingRequests()
        val commands = BridgeCommands(requests)
        commands.startBackup()
        commands.backupStatus()
        val (start, status) = requests.sent
        assertThat(start.kind).isEqualTo(Command.Kind.KIND_PARTITION_BACKUP)
        assertThat(start.readOnly).isFalse()
        assertThat(status.kind).isEqualTo(Command.Kind.KIND_PARTITION_HASH)
        assertThat(status.readOnly).isTrue()
        for (sent in requests.sent) {
            assertThat(PartitionPayload.ADAPTER.decode(sent.payload).partition).isEmpty()
        }
    }

    @Test
    fun typedPayloadsAreEncodedForTheBridge() = runTest {
        val requests = RecordingRequests()
        val commands = BridgeCommands(requests)
        commands.qmiRequest(service = 3, msgId = 0x24, tlvs = byteArrayOf(1, 2), timeoutMs = 700L)
        commands.efsRead("/nv/item_files/test", maxBytes = 512)
        commands.efsStat("/nv/item_files/test")
        commands.efsList("/nv/item_files")
        commands.partitionHash("modemst2")

        val qmi = QmiRequestPayload.ADAPTER.decode(requests.sent[0].payload)
        assertThat(qmi.service).isEqualTo(3)
        assertThat(qmi.msg_id).isEqualTo(0x24)
        assertThat(qmi.tlvs).isEqualTo(byteArrayOf(1, 2).toByteString())
        assertThat(requests.sent[0].timeoutMs).isEqualTo(700L)
        val read = EfsPathPayload.ADAPTER.decode(requests.sent[1].payload)
        assertThat(read.path).isEqualTo("/nv/item_files/test")
        assertThat(read.max_bytes).isEqualTo(512)
        assertThat(EfsPathPayload.ADAPTER.decode(requests.sent[3].payload).path).isEqualTo("/nv/item_files")
        assertThat(requests.sent[4].kind).isEqualTo(Command.Kind.KIND_PARTITION_HASH)
        assertThat(requests.sent[4].readOnly).isTrue()
    }

    @Test
    fun invalidArgumentsAreNotSent() = runTest {
        val requests = RecordingRequests()
        val commands = BridgeCommands(requests)
        val invalid = CommandOutcome.Failed(BridgeCommands.INVALID_ARGUMENT)
        assertThat(commands.qmiRequest(service = 256, msgId = 1, tlvs = ByteArray(0))).isEqualTo(invalid)
        assertThat(commands.qmiRequest(service = 1, msgId = 70_000, tlvs = ByteArray(0))).isEqualTo(invalid)
        assertThat(commands.efsRead("")).isEqualTo(invalid)
        assertThat(commands.efsRead("/nv/a", maxBytes = -1)).isEqualTo(invalid)
        assertThat(commands.efsStat("/nv/\u0000a")).isEqualTo(invalid)
        assertThat(commands.partitionBackup("../boot")).isEqualTo(invalid)
        assertThat(commands.applyMask(MaskSet.MASK_SET_UNSPECIFIED)).isEqualTo(invalid)
        assertThat(commands.applyMask(MaskSet.MASK_SET_CUSTOM)).isEqualTo(invalid)
        assertThat(commands.applyMask(MaskSet.MASK_SET_MINIMAL, customMask = byteArrayOf(1))).isEqualTo(invalid)
        assertThat(commands.startCapture(MaskSet.MASK_SET_STANDARD, maxBytes = -1L)).isEqualTo(invalid)
        assertThat(requests.sent).isEmpty()
    }

    @Test
    fun bridgeDownIsRefusedAsNotAvailable() = runTest {
        val requests = RecordingRequests(answer = { BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED) })
        val outcome = BridgeCommands(requests).verno()
        val expected = CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, BridgeReplyReasons.NOT_CONNECTED)
        assertThat(outcome).isEqualTo(expected)
    }

    @Test
    fun lostAnswerIsTimeoutForAChangeAndFailedForARead() = runTest {
        val requests = RecordingRequests(answer = { BridgeReply.Unknown(BridgeReplyReasons.CONNECTION_LOST) })
        val commands = BridgeCommands(requests)
        assertThat(commands.applyMask(MaskSet.MASK_SET_STANDARD)).isEqualTo(CommandOutcome.Timeout)
        assertThat(commands.verno()).isEqualTo(CommandOutcome.Failed(BridgeReplyReasons.CONNECTION_LOST))
    }

    @Test
    fun writesAndRestoresPassThrough() = runTest {
        val requests = RecordingRequests()
        val commands = BridgeCommands(requests)
        val write = commands.write(WriteRequest(txn_id = 5L, action_id = "block_2g"))
        assertThat(write).isInstanceOf(BridgeReply.Answered::class.java)
        assertThat(requests.writes.single().txn_id).isEqualTo(5L)
        commands.restoreAll()
        assertThat(requests.restores).isEqualTo(1)
    }

    @Test
    fun probeReportDecodesOnlyASuccessfulValidPayload() {
        val report = ProbeReport(chipset = "test-chip", sim_count = 2)
        val success = CommandOutcome.Success(report.encode())
        assertThat(BridgeCommands.probeReport(success)).isEqualTo(report)
        assertThat(BridgeCommands.probeReport(CommandOutcome.Timeout)).isNull()
        assertThat(BridgeCommands.probeReport(CommandOutcome.Success(byteArrayOf(0x0A, 0x05)))).isNull()
    }
}
