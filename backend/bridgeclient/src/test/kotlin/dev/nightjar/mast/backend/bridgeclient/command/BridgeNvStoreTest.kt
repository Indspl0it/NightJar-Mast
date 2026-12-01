package dev.nightjar.mast.backend.bridgeclient.command

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.dal.api.model.ExpectPrev
import dev.nightjar.mast.dal.api.model.NvReadResult
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Test
import java.io.IOException

class BridgeNvStoreTest {

    private class FakeRequests : BridgeRequests {
        var command: (Command.Kind) -> BridgeReply<CommandResult> = { ok(ByteArray(0)) }
        var write: (WriteRequest) -> BridgeReply<WriteResult> = { request ->
            BridgeReply.Answered(
                WriteResult(
                    txn_id = request.txn_id,
                    status = WriteResult.Status.STATUS_WRITTEN,
                    readback = request.nightjar_contract_v1_bytes,
                    readback_absent = request.unlink,
                ),
            )
        }
        var restore: () -> BridgeReply<RestoreReport> = { BridgeReply.Answered(RestoreReport(request_id = 1L)) }
        val writes = mutableListOf<WriteRequest>()
        val kinds = mutableListOf<Command.Kind>()

        override suspend fun sendCommand(
            kind: Command.Kind,
            payload: ByteString,
            timeoutMs: Long,
            readOnly: Boolean,
        ): BridgeReply<CommandResult> {
            assertThat(readOnly).isTrue()
            kinds += kind
            return command(kind)
        }

        override suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult> {
            writes += request
            return write(request)
        }

        override suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport> = restore()
    }

    private val requests = FakeRequests()
    private val store = BridgeNvStore(BridgeCommands(requests), allowList = { emptyList() })
    private val path = "/nv/item_files/test/item"

    @Test
    fun aReadGivesTheFileBytesAndAMissingFileIsAbsent() = runTest {
        requests.command = { ok(byteArrayOf(1)) }
        assertThat(store.read(path)).isEqualTo(NvReadResult.Present(byteArrayOf(1)))

        requests.command = { failed("not_found") }
        assertThat(store.read(path)).isEqualTo(NvReadResult.Absent)

        requests.command = { failed("modem_timeout") }
        assertThat(store.read(path)).isEqualTo(NvReadResult.Error("modem_timeout"))
        assertThat(requests.writes).isEmpty()
    }

    @Test
    fun aWriteSendsTheExactPreviousValueAndTheTransaction() = runTest {
        val result = store.write(path, byteArrayOf(1), ExpectPrev.Value(byteArrayOf(0)), TxnId(42))

        assertThat(result).isEqualTo(ControlResult.Done(byteArrayOf(1)))
        val sent = requests.writes.single()
        assertThat(sent.txn_id).isEqualTo(42L)
        assertThat(sent.efs_path).isEqualTo(path)
        assertThat(sent.nightjar_contract_v1_bytes).isEqualTo(byteArrayOf(1).toByteString())
        assertThat(sent.prev_bytes).isEqualTo(byteArrayOf(0).toByteString())
        assertThat(sent.absent).isNull()
        assertThat(sent.any).isNull()
        assertThat(sent.unlink).isFalse()
    }

    @Test
    fun aWriteWhoseOldValueWasNotSavedIsDoneAndSaysSo() = runTest {
        requests.write = {
            BridgeReply.Answered(
                WriteResult(
                    txn_id = it.txn_id,
                    status = WriteResult.Status.STATUS_WRITTEN,
                    readback = it.nightjar_contract_v1_bytes,
                    old_value_not_saved = true,
                ),
            )
        }
        val result = store.write(path, byteArrayOf(1), ExpectPrev.Absent, TxnId(1))
        assertThat(result).isEqualTo(ControlResult.Done(byteArrayOf(1), oldValueNotSaved = true))
        assertThat((result as ControlResult.Done).oldValueNotSaved).isTrue()
    }

    @Test
    fun aDeleteExpectsTheValueAndReportsTheFileGone() = runTest {
        val result = store.delete(path, ExpectPrev.Value(byteArrayOf(1)), TxnId(7))

        assertThat(result).isEqualTo(ControlResult.Done(null))
        val sent = requests.writes.single()
        assertThat(sent.unlink).isTrue()
        assertThat(sent.nightjar_contract_v1_bytes).isEqualTo(ByteString.EMPTY)
        assertThat(sent.prev_bytes).isEqualTo(byteArrayOf(1).toByteString())
    }

    @Test
    fun aWriteOverAMissingFileExpectsItAbsent() = runTest {
        store.write(path, byteArrayOf(1), ExpectPrev.Absent, TxnId(1))
        assertThat(requests.writes.single().absent).isTrue()
    }

    @Test
    fun nothingIsSentWithoutATransactionOrAnExactPreviousValue() = runTest {
        val noTxn = store.write(path, byteArrayOf(1), ExpectPrev.Absent, TxnId(0))
        val digestOnly = store.write(path, byteArrayOf(1), ExpectPrev.Sha256(ByteArray(32)), TxnId(1))
        val empty = store.write(path, ByteArray(0), ExpectPrev.Absent, TxnId(1))

        assertThat((noTxn as ControlResult.Refused).reason).isEqualTo(RefuseReason.NO_TXN)
        assertThat((digestOnly as ControlResult.Refused).reason).isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(empty).isInstanceOf(ControlResult.Refused::class.java)
        assertThat(requests.writes).isEmpty()
    }

    @Test
    fun theGuardedWriterRefusalsKeepTheirReason() = runTest {
        val cases = mapOf(
            WriteResult.Status.STATUS_REFUSED_ALLOWLIST to RefuseReason.NOT_ALLOW_LISTED,
            WriteResult.Status.STATUS_REFUSED_NEVER_TOUCH to RefuseReason.NEVER_TOUCH,
            WriteResult.Status.STATUS_REFUSED_PREV_MISMATCH to RefuseReason.PREV_MISMATCH,
            WriteResult.Status.STATUS_REFUSED_NO_TXN to RefuseReason.NO_TXN,
        )
        for ((status, reason) in cases) {
            requests.write = { BridgeReply.Answered(WriteResult(txn_id = it.txn_id, status = status)) }
            val result = store.write(path, byteArrayOf(1), ExpectPrev.Absent, TxnId(1))
            assertThat((result as ControlResult.Refused).reason).isEqualTo(reason)
        }
        requests.write = { BridgeReply.Answered(WriteResult(txn_id = it.txn_id, status = WriteResult.Status.STATUS_IO_ERROR)) }
        assertThat(store.write(path, byteArrayOf(1), ExpectPrev.Absent, TxnId(1)))
            .isEqualTo(ControlResult.Failed("io_error"))
    }

    @Test
    fun aWriteThatWasNotSentIsRefusedAndAWriteWithoutAnswerThrows() = runTest {
        requests.write = { BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED) }
        val notSent = store.write(path, byteArrayOf(1), ExpectPrev.Absent, TxnId(1))
        assertThat((notSent as ControlResult.Refused).reason).isEqualTo(RefuseReason.NOT_AVAILABLE)

        requests.write = { BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT) }
        val thrown = runCatching { store.write(path, byteArrayOf(1), ExpectPrev.Absent, TxnId(1)) }
        assertThat(thrown.exceptionOrNull()).isInstanceOf(IOException::class.java)
    }

    @Test
    fun restoreAllCountsTheRestoredAndTheFailedEntries() = runTest {
        requests.restore = {
            BridgeReply.Answered(
                RestoreReport(
                    request_id = 1L,
                    items = listOf(
                        RestoreReport.Item(txn_id = 1L, status = WriteResult.Status.STATUS_WRITTEN),
                        RestoreReport.Item(txn_id = 2L, status = WriteResult.Status.STATUS_IO_ERROR),
                    ),
                ),
            )
        }
        assertThat(store.restoreAll()).isEqualTo(RestoreAllResult.Done(restored = 1, failed = 1))

        requests.restore = { BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED) }
        assertThat(store.restoreAll()).isEqualTo(RestoreAllResult.NotDone(BridgeReplyReasons.NOT_CONNECTED))
    }

    @Test
    fun statAndListParseTheBridgeFormats() = runTest {
        val stat = ByteArray(24).also {
            it[0] = 0x00
            it[1] = 0x40 // mode 0x4000: a directory
            it[4] = 3 // size 3
        }
        requests.command = { ok(stat) }
        val parsed = store.stat("/nv/item_files")
        assertThat(parsed?.isDirectory).isTrue()
        assertThat(parsed?.sizeBytes).isEqualTo(3L)

        requests.command = { failed("not_found") }
        assertThat(store.stat(path)).isNull()

        val name = "item".toByteArray()
        val listing = ByteArray(9 + 22 + name.size).also {
            it[0] = 1 // one entry
            it[9] = 0 // a file
            it[9 + 21] = name.size.toByte()
            name.copyInto(it, 9 + 22)
        }
        requests.command = { ok(listing) }
        val entries = store.list("/nv/item_files/test")
        assertThat(entries.single().path).isEqualTo(path)
        assertThat(entries.single().isDirectory).isFalse()
    }

    private companion object {
        fun ok(payload: ByteArray): BridgeReply<CommandResult> = BridgeReply.Answered(
            CommandResult(id = 1L, status = CommandResult.Status.STATUS_OK, payload = payload.toByteString()),
        )

        fun failed(code: String): BridgeReply<CommandResult> = BridgeReply.Answered(
            CommandResult(id = 1L, status = CommandResult.Status.STATUS_ERROR, error_code = code),
        )
    }
}
