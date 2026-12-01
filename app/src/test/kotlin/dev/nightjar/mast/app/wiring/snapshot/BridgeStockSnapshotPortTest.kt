package dev.nightjar.mast.app.wiring.snapshot

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.enforcement.snapshot.SnapshotAnswer
import dev.nightjar.mast.enforcement.snapshot.SnapshotOrigin
import dev.nightjar.mast.enforcement.snapshot.SnapshotScope
import dev.nightjar.mast.enforcement.snapshot.SnapshotState
import dev.nightjar.mast.enforcement.snapshot.StockItem
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.ExtAck
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.SnapshotBegin
import nightjar.contract.v1.SnapshotItem
import nightjar.contract.v1.SnapshotRecord
import nightjar.contract.v1.SnapshotStatus
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.junit.Test

class BridgeStockSnapshotPortTest {
    private class Requests : BridgeRequests {
        val begins = mutableListOf<SnapshotBegin>()
        val records = mutableListOf<SnapshotRecord>()
        var statusReply: BridgeReply<SnapshotStatus> = BridgeReply.Answered(SnapshotStatus())
        var recordReply: BridgeReply<ExtAck> = BridgeReply.Answered(ExtAck(status = ExtStatus.EXT_STATUS_OK))

        override suspend fun sendCommand(
            kind: Command.Kind,
            payload: ByteString,
            timeoutMs: Long,
            readOnly: Boolean,
        ): BridgeReply<CommandResult> = BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

        override suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult> =
            BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

        override suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport> =
            BridgeReply.NotSent(BridgeReplyReasons.UNSUPPORTED)

        override suspend fun sendSnapshotBegin(request: SnapshotBegin, timeoutMs: Long): BridgeReply<SnapshotStatus> {
            begins += request
            return statusReply
        }

        override suspend fun sendSnapshotRecord(request: SnapshotRecord, timeoutMs: Long): BridgeReply<ExtAck> {
            records += request
            return recordReply
        }

        override suspend fun sendSnapshotStatus(timeoutMs: Long): BridgeReply<SnapshotStatus> = statusReply
    }

    private val requests = Requests()
    private val port = BridgeStockSnapshotPort({ BridgeCommands(requests) }, { 1_700_000_000_000L })

    private fun status(state: SnapshotStatus.State, origin: SnapshotStatus.Origin = SnapshotStatus.Origin.ORIGIN_FRESH) =
        SnapshotStatus(
            status = ExtStatus.EXT_STATUS_OK,
            state = state,
            origin = origin,
            generation = 4L,
            unknown_items = listOf(SnapshotItem(key = "airplane", state = SnapshotItem.State.STATE_UNKNOWN)),
            sim_key_prefixes = listOf("a1b2"),
            open_journal_entries = 2,
        )

    @Test
    fun `a begin sends the scope, the slot, the items and the serial digits`() = runTest {
        requests.statusReply = BridgeReply.Answered(status(SnapshotStatus.State.STATE_SEALED_PARTIAL))

        val answer = port.begin(
            SnapshotScope.SIM,
            1,
            listOf(StockItem.value("a", "1"), StockItem.absent("b"), StockItem.unknown("c", "timeout")),
            "8991000000000000001".toByteArray(Charsets.US_ASCII),
        )

        val sent = requests.begins.single()
        assertThat(sent.scope).isEqualTo(SnapshotBegin.Scope.SCOPE_SIM)
        assertThat(sent.sim_slot).isEqualTo(1)
        assertThat(sent.sim_serial_digits).isEqualTo("8991000000000000001".encodeUtf8())
        assertThat(sent.framework_items.map { it.state }).containsExactly(
            SnapshotItem.State.STATE_VALUE,
            SnapshotItem.State.STATE_ABSENT,
            SnapshotItem.State.STATE_UNKNOWN,
        ).inOrder()
        assertThat(sent.framework_items[0].value_).isEqualTo("1")
        assertThat(sent.framework_items[1].value_).isEmpty()
        assertThat(sent.framework_items[2].reason).isEqualTo("timeout")
        val report = (answer as SnapshotAnswer.Reported).report
        assertThat(report.state).isEqualTo(SnapshotState.SEALED_PARTIAL)
        assertThat(report.origin).isEqualTo(SnapshotOrigin.FRESH)
        assertThat(report.generation).isEqualTo(4L)
        assertThat(report.unknownKeys).containsExactly("airplane")
        assertThat(report.simKeyPrefixes).containsExactly("a1b2")
        assertThat(report.openJournalEntries).isEqualTo(2)
    }

    @Test
    fun `the global scope sends no serial digits`() = runTest {
        requests.statusReply = BridgeReply.Answered(status(SnapshotStatus.State.STATE_NONE))

        port.begin(SnapshotScope.GLOBAL, -1, emptyList(), null)

        assertThat(requests.begins.single().scope).isEqualTo(SnapshotBegin.Scope.SCOPE_GLOBAL)
        assertThat(requests.begins.single().sim_serial_digits).isEqualTo(ByteString.EMPTY)
    }

    @Test
    fun `each state and origin of the bridge maps to its own`() = runTest {
        val states = mapOf(
            SnapshotStatus.State.STATE_NONE to SnapshotState.NONE,
            SnapshotStatus.State.STATE_SEALED to SnapshotState.SEALED,
            SnapshotStatus.State.STATE_SEALED_PARTIAL to SnapshotState.SEALED_PARTIAL,
            SnapshotStatus.State.STATE_DAMAGED to SnapshotState.DAMAGED,
            SnapshotStatus.State.STATE_NEWER_SCHEMA to SnapshotState.NEWER_SCHEMA,
        )
        for ((wire, expected) in states) {
            requests.statusReply = BridgeReply.Answered(status(wire))
            assertThat((port.status() as SnapshotAnswer.Reported).report.state).isEqualTo(expected)
        }
        val origins = mapOf(
            SnapshotStatus.Origin.ORIGIN_UNSPECIFIED to SnapshotOrigin.UNKNOWN,
            SnapshotStatus.Origin.ORIGIN_CARRIED_OVER to SnapshotOrigin.CARRIED_OVER,
            SnapshotStatus.Origin.ORIGIN_AFTER_EARLIER_INSTALL to SnapshotOrigin.AFTER_EARLIER_INSTALL,
            SnapshotStatus.Origin.ORIGIN_UPGRADED to SnapshotOrigin.UPGRADED,
        )
        for ((wire, expected) in origins) {
            requests.statusReply = BridgeReply.Answered(status(SnapshotStatus.State.STATE_SEALED, wire))
            assertThat((port.status() as SnapshotAnswer.Reported).report.origin).isEqualTo(expected)
        }
    }

    @Test
    fun `a status without a state is a failure and never a guess`() = runTest {
        requests.statusReply = BridgeReply.Answered(status(SnapshotStatus.State.STATE_UNSPECIFIED))

        assertThat(port.status()).isEqualTo(SnapshotAnswer.Failed("no_state"))
    }

    @Test
    fun `a refusal of the bridge is a failure with its code`() = runTest {
        requests.statusReply = BridgeReply.Answered(
            SnapshotStatus(status = ExtStatus.EXT_STATUS_REFUSED, error_code = "busy_writer"),
        )

        assertThat(port.status()).isEqualTo(SnapshotAnswer.Failed("busy_writer"))
    }

    @Test
    fun `a bridge that is not connected or does not answer is a failure`() = runTest {
        requests.statusReply = BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        assertThat(port.status()).isEqualTo(SnapshotAnswer.Failed(BridgeReplyReasons.NOT_CONNECTED))

        requests.statusReply = BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT)
        assertThat(port.status()).isEqualTo(SnapshotAnswer.Failed(BridgeReplyReasons.TIMEOUT))
    }

    @Test
    fun `a record carries a transaction ID that is never 0 and is not kept unless the bridge says OK`() = runTest {
        val first = port.record(StockItem.value("airplane", "0"), -1)
        requests.recordReply = BridgeReply.Answered(ExtAck(status = ExtStatus.EXT_STATUS_REFUSED))
        val refused = port.record(StockItem.value("airplane", "0"), -1)
        requests.recordReply = BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT)
        val unknown = port.record(StockItem.value("oplus_sa_mode", "3"), 1)
        requests.recordReply = BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)
        val notSent = port.record(StockItem.value("airplane", "0"), -1)

        assertThat(first).isTrue()
        assertThat(refused).isFalse()
        assertThat(unknown).isFalse()
        assertThat(notSent).isFalse()
        assertThat(requests.records.map { it.txn_id }.toSet()).hasSize(4)
        assertThat(requests.records.all { it.txn_id != 0L }).isTrue()
        assertThat(requests.records[2].sim_slot).isEqualTo(1)
        assertThat(requests.records[2].item!!.key).isEqualTo("oplus_sa_mode")
    }
}
