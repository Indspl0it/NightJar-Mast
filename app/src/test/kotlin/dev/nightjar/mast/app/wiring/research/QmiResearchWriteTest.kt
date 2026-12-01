package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.research.qmi.QmiRefusal
import dev.nightjar.mast.research.qmi.QmiWriteResult
import dev.nightjar.mast.research.write.QmiTarget
import dev.nightjar.mast.research.write.RefusalReason
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import dev.nightjar.mast.research.write.ResearchWriteRequest
import dev.nightjar.mast.research.write.WriteKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString.Companion.toByteString
import org.junit.Test

/** The research write of one QMI message: the submitter, the journal record and the console client. */
class QmiResearchWriteTest {

    private class MemoryJournal : JournalStore {
        val records = MutableStateFlow<Map<TxnId, JournalRecord>>(emptyMap())

        override suspend fun begin(record: JournalRecord): Boolean {
            if (record.state != JournalState.BEGUN || records.value.containsKey(record.txnId)) return false
            records.value = records.value + (record.txnId to record)
            return true
        }

        override suspend fun transition(txn: TxnId, state: JournalState, atMs: Long, readback: String?, abortReason: String?): Boolean {
            val old = records.value[txn] ?: return false
            if (old.state != JournalState.BEGUN) return false
            records.value = records.value + (txn to old.copy(state = state, readback = readback ?: old.readback, abortReason = abortReason, committedMs = if (state == JournalState.COMMITTED) atMs else old.committedMs))
            return true
        }

        override suspend fun get(txn: TxnId) = records.value[txn]
        override suspend fun unresolved() = records.value.values.filter { it.state == JournalState.BEGUN }
        override suspend fun newestFirst(limit: Int, before: TxnId?) =
            records.value.values.sortedByDescending { it.txnId.value }.take(limit)
        override fun observe(limit: Int): Flow<List<JournalRecord>> = records.map { it.values.sortedByDescending { r -> r.txnId.value }.take(limit) }
    }

    private val tlvs = byteArrayOf(0x01, 1, 0, 0x01)
    private val response = byteArrayOf(0x02, 4, 0, 0, 0, 0, 0)
    private val responseHex = "02040000000000"

    private fun reply(status: WriteResult.Status, readback: ByteArray? = response, notSaved: Boolean = true) =
        BridgeReply.Answered(
            WriteResult(
                txn_id = 1,
                status = status,
                readback = (readback ?: ByteArray(0)).toByteString(),
                readback_absent = readback == null,
                old_value_not_saved = notSaved,
            ),
        )

    private fun submitter(
        journal: JournalStore,
        researchOn: Boolean = true,
        send: suspend (WriteRequest) -> BridgeReply<WriteResult>,
    ): GuardedResearchWriteSubmitter {
        var next = 0L
        return GuardedResearchWriteSubmitter(journal, send, { TxnId(++next) }, { 1_000L }, { researchOn })
    }

    private fun request() = ResearchWriteRequest.qmi(2, 0x2E, tlvs)

    @Test
    fun theTargetTextRoundTripsAndRefusesOtherText() {
        assertThat(QmiTarget.format(2, 0x2E)).isEqualTo("qmi:2/0x002E")
        assertThat(QmiTarget.parse("qmi:2/0x002E")).isEqualTo(2 to 0x2E)
        assertThat(QmiTarget.parse("/nv/item_files/x")).isNull()
        assertThat(QmiTarget.parse("qmi:300/0x0001")).isNull()
        assertThat(QmiTarget.parse("qmi:2/46")).isNull()
        assertThat(QmiTarget.parse("qmi:2/0x10000")).isNull()
    }

    @Test
    fun aMessageIsSentWithAQmiTargetAndTheResponseCommitsTheRecord() = runTest {
        val journal = MemoryJournal()
        val sent = mutableListOf<WriteRequest>()

        val outcome = submitter(journal) { sent += it; reply(WriteResult.Status.STATUS_WRITTEN) }.submit(request())

        val message = sent.single().qmi_msg
        assertThat(message?.service).isEqualTo(2)
        assertThat(message?.msg_id).isEqualTo(0x2E)
        assertThat(sent.single().efs_path).isNull()
        assertThat(sent.single().any).isEqualTo(true)
        assertThat(sent.single().nightjar_contract_v1_bytes.toByteArray()).isEqualTo(tlvs)
        assertThat(outcome).isEqualTo(ResearchWriteOutcome.Applied(TxnId(1), responseHex, oldValueNotSaved = true, response = responseHex))
        val record = journal.records.value.getValue(TxnId(1))
        assertThat(record.state).isEqualTo(JournalState.COMMITTED)
        assertThat(record.mechanism).isEqualTo("qmi")
        assertThat(record.trigger).isEqualTo(ResearchWriteRequest.TRIGGER)
        assertThat(record.readback).isEqualTo(responseHex)
        assertThat(record.target).isEqualTo("qmi:2/0x002E")
    }

    @Test
    fun aModemErrorFailsTheRecordAndKeepsTheResponse() = runTest {
        val journal = MemoryJournal()
        val error = byteArrayOf(0x02, 4, 0, 1, 0, 0x1A, 0)

        val outcome = submitter(journal) { reply(WriteResult.Status.STATUS_IO_ERROR, error) }.submit(request())

        assertThat(outcome).isEqualTo(ResearchWriteOutcome.Failed(TxnId(1), "modem_error", "02040001001a00"))
        assertThat(journal.records.value.getValue(TxnId(1)).state).isEqualTo(JournalState.FAILED)
    }

    @Test
    fun noAnswerFromTheModemClosesTheRecordAsAnUnknownOutcome() = runTest {
        val journal = MemoryJournal()

        val outcome = submitter(journal) { reply(WriteResult.Status.STATUS_IO_ERROR, ByteArray(0)) }.submit(request())

        assertThat(outcome).isEqualTo(ResearchWriteOutcome.Failed(TxnId(1), "outcome_unknown"))
        assertThat(journal.records.value.getValue(TxnId(1)).state).isEqualTo(JournalState.FAILED)
        assertThat(journal.records.value.getValue(TxnId(1)).abortReason).isEqualTo("outcome_unknown")
    }

    @Test
    fun aReplyWithAnUnknownValueClosesTheRecordInsteadOfLeavingItOpen() = runTest {
        val journal = MemoryJournal()

        val outcome = submitter(journal) { BridgeReply.Unknown("link_lost") }.submit(request())

        assertThat(outcome).isEqualTo(ResearchWriteOutcome.Failed(TxnId(1), "outcome_unknown"))
        assertThat(journal.unresolved()).isEmpty()
    }

    @Test
    fun aMessageThatWasNotSentAbortsTheRecord() = runTest {
        val journal = MemoryJournal()

        val outcome = submitter(journal) { BridgeReply.NotSent("no_link") }.submit(request())

        assertThat(outcome).isEqualTo(ResearchWriteOutcome.Failed(TxnId(1), "not_sent:no_link"))
        assertThat(journal.records.value.getValue(TxnId(1)).state).isEqualTo(JournalState.ABORTED)
    }

    @Test
    fun theImeiBanIsAHardBanAndAnAllowTableRefusalDependsOnResearchMode() = runTest {
        val banned = submitter(MemoryJournal()) { reply(WriteResult.Status.STATUS_REFUSED_NEVER_TOUCH, null) }.submit(request())
        assertThat(banned).isEqualTo(ResearchWriteOutcome.Refused(RefusalReason.HARD_BAN, "refused_never_touch", TxnId(1)))

        val off = submitter(MemoryJournal(), researchOn = false) { reply(WriteResult.Status.STATUS_REFUSED_ALLOWLIST, null) }.submit(request())
        assertThat((off as ResearchWriteOutcome.Refused).reason).isEqualTo(RefusalReason.LOCKED)

        val journal = MemoryJournal()
        val on = submitter(journal) { reply(WriteResult.Status.STATUS_REFUSED_ALLOWLIST, null) }.submit(request())
        assertThat((on as ResearchWriteOutcome.Refused).reason).isEqualTo(RefusalReason.OTHER)
        assertThat(journal.records.value.getValue(TxnId(1)).state).isEqualTo(JournalState.ABORTED)
    }

    @Test
    fun theRecentListShowsAQmiWriteWithItsKindAndResponse() = runTest {
        val journal = MemoryJournal()
        submitter(journal) { reply(WriteResult.Status.STATUS_WRITTEN) }.submit(request())

        val recent = submitter(journal) { reply(WriteResult.Status.STATUS_WRITTEN) }.recent(5).single()

        assertThat(recent.kind).isEqualTo(WriteKind.QMI_MESSAGE)
        assertThat(recent.target).isEqualTo("qmi:2/0x002E")
        assertThat((recent.outcome as ResearchWriteOutcome.Applied).response).isEqualTo(responseHex)
    }

    @Test
    fun aQmiRecordIsAResearchRecordThatTheStartUpResolutionAndRestoreEverythingSkip() = runTest {
        val journal = MemoryJournal()
        submitter(journal) { reply(WriteResult.Status.STATUS_WRITTEN) }.submit(request())

        // The trigger is the one that the resolver, the fold and Restore everything skip.
        assertThat(journal.records.value.getValue(TxnId(1)).trigger).isEqualTo("research")
        assertThat(journal.records.value.getValue(TxnId(1)).revertOf).isNull()
    }

    @Test
    fun theConsoleClientMapsEveryOutcome() = runTest {
        val cases = listOf(
            ResearchWriteOutcome.Applied(TxnId(1), responseHex, true, responseHex) to "answered",
            ResearchWriteOutcome.Failed(TxnId(1), "modem_error", "02040001001a00") to "modem_error",
            ResearchWriteOutcome.Failed(TxnId(1), "outcome_unknown") to "unknown",
            ResearchWriteOutcome.Failed(TxnId(1), "not_sent:no_link") to "not_sent",
            ResearchWriteOutcome.Refused(RefusalReason.HARD_BAN, "x", TxnId(1)) to "ban",
            ResearchWriteOutcome.Refused(RefusalReason.LOCKED, "x", TxnId(1)) to "locked",
            ResearchWriteOutcome.Refused(RefusalReason.OTHER, "x", TxnId(1)) to "not_allowed",
            ResearchWriteOutcome.Pending(TxnId(1), "x") to "unknown",
            ResearchWriteOutcome.NotAvailable to "not_sent",
        )
        cases.forEach { (outcome, expected) ->
            val result = SubmitterQmiWriteClient.resultOf(outcome)
            val shown = when (result) {
                is QmiWriteResult.Answered -> "answered"
                is QmiWriteResult.ModemError -> "modem_error"
                is QmiWriteResult.Refused -> when (result.reason) {
                    QmiRefusal.HARD_BAN -> "ban"
                    QmiRefusal.LOCKED -> "locked"
                    QmiRefusal.NOT_ALLOWED -> "not_allowed"
                    QmiRefusal.BUSY -> "busy"
                }
                is QmiWriteResult.NotSent -> "not_sent"
                QmiWriteResult.OutcomeUnknown -> "unknown"
            }
            assertThat(shown).isEqualTo(expected)
        }
        val answered = SubmitterQmiWriteClient.resultOf(cases[0].first) as QmiWriteResult.Answered
        assertThat(answered.bytes).isEqualTo(response)
    }

    @Test
    fun theConsoleClientSendsTheMessageThroughTheSubmitter() = runTest {
        val sent = mutableListOf<WriteRequest>()
        val client = SubmitterQmiWriteClient(submitter(MemoryJournal()) { sent += it; reply(WriteResult.Status.STATUS_WRITTEN) })

        val result = client.write(2, 0x2E, tlvs)

        assertThat(result).isInstanceOf(QmiWriteResult.Answered::class.java)
        assertThat(sent.single().qmi_msg?.msg_id).isEqualTo(0x2E)
        // A request over the byte limit never leaves the app.
        val big = client.write(2, 0x2E, ByteArray(ResearchWriteRequest.MAX_VALUE_BYTES + 1))
        assertThat(big).isEqualTo(QmiWriteResult.NotSent("bad_request"))
        assertThat(sent).hasSize(1)
    }
}
