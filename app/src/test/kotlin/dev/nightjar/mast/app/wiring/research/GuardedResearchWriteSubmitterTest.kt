package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.research.write.RefusalReason
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import dev.nightjar.mast.research.write.ResearchWriteRequest
import dev.nightjar.mast.research.write.WriteKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString.Companion.toByteString
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GuardedResearchWriteSubmitterTest {

    private class MemoryJournal : JournalStore {
        val records = MutableStateFlow<Map<TxnId, JournalRecord>>(emptyMap())

        override suspend fun begin(record: JournalRecord): Boolean {
            if (record.state != JournalState.BEGUN || records.value.containsKey(record.txnId)) return false
            records.value = records.value + (record.txnId to record)
            return true
        }

        override suspend fun transition(txn: TxnId, state: JournalState, atMs: Long, readback: String?, abortReason: String?): Boolean {
            val old = records.value[txn] ?: return false
            val allowed = (old.state == JournalState.BEGUN && state in setOf(JournalState.COMMITTED, JournalState.ABORTED, JournalState.FAILED)) ||
                (old.state == JournalState.COMMITTED && state == JournalState.REVERTED)
            if (!allowed) return false
            records.value = records.value + (
                txn to old.copy(
                    state = state,
                    readback = readback ?: old.readback,
                    abortReason = abortReason,
                    committedMs = if (state == JournalState.COMMITTED) atMs else old.committedMs,
                    revertedMs = if (state == JournalState.REVERTED) atMs else old.revertedMs,
                )
                )
            return true
        }

        override suspend fun get(txn: TxnId) = records.value[txn]
        override suspend fun unresolved() = records.value.values.filter { it.state == JournalState.BEGUN }
        override suspend fun newestFirst(limit: Int, before: TxnId?) =
            records.value.values.sortedByDescending { it.txnId.value }.take(limit)
        override fun observe(limit: Int): Flow<List<JournalRecord>> = records.map { it.values.sortedByDescending { r -> r.txnId.value }.take(limit) }
    }

    private val path = "/nv/item_files/modem/test"

    private fun written(request: WriteRequest, readback: ByteArray? = request.nightjar_contract_v1_bytes.toByteArray()) =
        BridgeReply.Answered(
            WriteResult(
                txn_id = request.txn_id,
                status = WriteResult.Status.STATUS_WRITTEN,
                readback = (readback ?: ByteArray(0)).toByteString(),
                readback_absent = readback == null,
            ),
        )

    private fun submitter(
        journal: JournalStore,
        send: suspend (WriteRequest) -> BridgeReply<WriteResult>,
    ): GuardedResearchWriteSubmitter {
        var next = 0L
        return GuardedResearchWriteSubmitter(journal, send, { TxnId(++next) }, { 1_000L })
    }

    @Test
    fun aWriteRunsAtOnce() = runTest {
        val journal = MemoryJournal()
        val sent = mutableListOf<WriteRequest>()

        submitter(journal, { sent += it; written(it) })
            .submit(ResearchWriteRequest(WriteKind.NV_ITEM, path, byteArrayOf(0), byteArrayOf(1)))

        assertThat(sent).hasSize(1)
        assertThat(testScheduler.currentTime).isEqualTo(0L)
        assertThat(journal.records.value.getValue(TxnId(1)).state).isEqualTo(JournalState.COMMITTED)
    }

    @Test
    fun aWriteAcceptsAnyPreviousValue() = runTest {
        val journal = MemoryJournal()
        val sent = mutableListOf<WriteRequest>()

        submitter(journal, { sent += it; written(it) })
            .submit(ResearchWriteRequest(WriteKind.NV_ITEM, path, byteArrayOf(0), byteArrayOf(1)))

        assertThat(sent.single().any).isEqualTo(true)
        assertThat(sent.single().prev_bytes).isNull()
        assertThat(journal.records.value.getValue(TxnId(1)).prevValue).isEqualTo("00")
    }

    @Test
    fun aCancelAfterTheBeginRecordStillSettlesTheRecord() = runTest {
        val journal = MemoryJournal()
        val reply = CompletableDeferred<Unit>()
        val job = launch {
            submitter(journal, { request -> reply.await(); written(request) })
                .submit(ResearchWriteRequest(WriteKind.NV_ITEM, path, byteArrayOf(0), byteArrayOf(1)))
        }
        runCurrent()
        assertThat(journal.records.value.getValue(TxnId(1)).state).isEqualTo(JournalState.BEGUN)

        job.cancel()
        reply.complete(Unit)
        job.join()

        assertThat(journal.records.value.getValue(TxnId(1)).state).isEqualTo(JournalState.COMMITTED)
    }

    @Test
    fun aMatchingReadBackCommitsOneTransaction() = runTest {
        val journal = MemoryJournal()
        val sent = mutableListOf<WriteRequest>()
        val outcome = submitter(journal, { sent += it; written(it) })
            .submit(ResearchWriteRequest(WriteKind.NV_ITEM, path, byteArrayOf(0), byteArrayOf(1)))

        assertThat(outcome).isEqualTo(ResearchWriteOutcome.Applied(TxnId(1), "01"))
        val request = sent.single()
        assertThat(request.efs_path).isEqualTo(path)
        assertThat(request.prev_bytes).isNull()
        assertThat(request.absent).isNull()
        assertThat(request.any).isTrue()
        val record = journal.records.value.getValue(TxnId(1))
        assertThat(record.state).isEqualTo(JournalState.COMMITTED)
        assertThat(record.trigger).isEqualTo(ResearchWriteRequest.TRIGGER)
        assertThat(record.prevValue).isEqualTo("00")
        assertThat(record.newValue).isEqualTo("01")
    }

    @Test
    fun theJournalHoldsTheTransactionBeforeTheWriteIsSent() = runTest {
        val journal = MemoryJournal()
        var stateAtSend: JournalState? = null
        submitter(journal, { stateAtSend = journal.records.value[TxnId(it.txn_id)]?.state; written(it) })
            .submit(ResearchWriteRequest(WriteKind.NV_ITEM, path, null, byteArrayOf(1)))

        assertThat(stateAtSend).isEqualTo(JournalState.BEGUN)
    }

    @Test
    fun anItemThatDidNotExistIsRecordedAsAbsentAndSentWithAnyPreviousValue() = runTest {
        val journal = MemoryJournal()
        val sent = mutableListOf<WriteRequest>()
        submitter(journal, { sent += it; written(it) })
            .submit(ResearchWriteRequest(WriteKind.NV_ITEM, path, null, byteArrayOf(1)))

        assertThat(sent.single().any).isTrue()
        assertThat(sent.single().absent).isNull()
        assertThat(journal.records.value.getValue(TxnId(1)).prevAbsent).isTrue()
    }

    @Test
    fun aMismatchIsReportedAsFailedAndNothingIsWrittenBack() = runTest {
        val journal = MemoryJournal()
        val sent = mutableListOf<WriteRequest>()
        val outcome = submitter(journal, { request ->
            sent += request
            written(request, byteArrayOf(9))
        }).submit(ResearchWriteRequest(WriteKind.NV_ITEM, path, byteArrayOf(0), byteArrayOf(1)))

        assertThat(outcome).isEqualTo(ResearchWriteOutcome.Failed(TxnId(1), "readback_mismatch", response = "09"))
        assertThat(sent).hasSize(1)
        val record = journal.records.value.getValue(TxnId(1))
        assertThat(record.state).isEqualTo(JournalState.FAILED)
        assertThat(record.readback).isEqualTo("09")
        assertThat(journal.records.value).hasSize(1)
    }

    @Test
    fun aMismatchOnANewItemSendsNoSecondRequest() = runTest {
        val sent = mutableListOf<WriteRequest>()
        val outcome = submitter(MemoryJournal(), { request ->
            sent += request
            written(request, byteArrayOf(9))
        }).submit(ResearchWriteRequest(WriteKind.NV_ITEM, path, null, byteArrayOf(1)))

        assertThat(outcome).isInstanceOf(ResearchWriteOutcome.Failed::class.java)
        assertThat(sent).hasSize(1)
    }

    @Test
    fun aRefusalAbortsTheTransaction() = runTest {
        val journal = MemoryJournal()
        val outcome = submitter(journal, {
            BridgeReply.Answered(WriteResult(txn_id = it.txn_id, status = WriteResult.Status.STATUS_REFUSED_NEVER_TOUCH))
        }).submit(ResearchWriteRequest(WriteKind.NV_ITEM, path, byteArrayOf(0), byteArrayOf(1)))

        assertThat(outcome).isEqualTo(ResearchWriteOutcome.Refused(RefusalReason.HARD_BAN, "refused_never_touch", TxnId(1)))
        assertThat(journal.records.value.getValue(TxnId(1)).state).isEqualTo(JournalState.ABORTED)
    }

    @Test
    fun aWriteWhoseOldValueWasNotSavedIsStillApplied() = runTest {
        val journal = MemoryJournal()
        val outcome = submitter(journal, { request ->
            BridgeReply.Answered(
                WriteResult(
                    txn_id = request.txn_id,
                    status = WriteResult.Status.STATUS_WRITTEN,
                    readback = request.nightjar_contract_v1_bytes,
                    old_value_not_saved = true,
                ),
            )
        }).submit(ResearchWriteRequest(WriteKind.NV_ITEM, path, byteArrayOf(0), byteArrayOf(1)))

        assertThat(outcome).isEqualTo(ResearchWriteOutcome.Applied(TxnId(1), "01", oldValueNotSaved = true))
        assertThat(journal.records.value.getValue(TxnId(1)).state).isEqualTo(JournalState.COMMITTED)
    }

    @Test
    fun anUnknownReplyKeepsTheTransactionOpen() = runTest {
        val journal = MemoryJournal()
        val outcome = submitter(journal, { BridgeReply.Unknown("timeout") })
            .submit(ResearchWriteRequest(WriteKind.NV_ITEM, path, byteArrayOf(0), byteArrayOf(1)))

        assertThat(outcome).isInstanceOf(ResearchWriteOutcome.Pending::class.java)
        assertThat(journal.records.value.getValue(TxnId(1)).state).isEqualTo(JournalState.BEGUN)
    }

    @Test
    fun recentListsAFailedMismatchWrite() = runTest {
        val journal = MemoryJournal()
        val submitter = submitter(journal, { request -> written(request, byteArrayOf(9)) })
        submitter.submit(ResearchWriteRequest(WriteKind.NV_ITEM, path, byteArrayOf(0), byteArrayOf(1)))

        val recent = submitter.recent(10)

        assertThat(recent.map { it.txn }).containsExactly(TxnId(1))
        assertThat(recent.single().outcome)
            .isEqualTo(ResearchWriteOutcome.Failed(TxnId(1), "readback_mismatch", response = "09"))
        assertThat(journal.observe(10).first()).hasSize(1)
    }
}
