package dev.nightjar.mast.app.wiring.research

import dev.nightjar.mast.app.wiring.bridge.OldValueNotSaved
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.research.qmi.QmiRefusal
import dev.nightjar.mast.research.qmi.QmiWriteClient
import dev.nightjar.mast.research.qmi.QmiWriteResult
import dev.nightjar.mast.research.write.QmiTarget
import dev.nightjar.mast.research.write.RefusalReason
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import dev.nightjar.mast.research.write.ResearchWriteRecord
import dev.nightjar.mast.research.write.ResearchWriteRequest
import dev.nightjar.mast.research.write.ResearchWriteSubmitter
import dev.nightjar.mast.research.write.WriteKind
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.toByteString

/**
 * [ResearchWriteSubmitter] over the enforcement journal and the bridge guarded writer.
 *
 * One write is one journal transaction with the trigger [ResearchWriteRequest.TRIGGER]:
 *
 * 1. Persist the BEGUN record, with the previous and the new value, before anything is sent.
 * 2. Send one `WriteRequest` that accepts any previous value. The previous value that the screen
 *    read stays in the record only. The bridge checks the IMEI ban and reads the value back. A
 *    refusal aborts the transaction. When the bridge cannot save the old value, the write still
 *    applies and the result says so.
 * 3. Compare the read-back with the new value. A match commits the transaction. A mismatch
 *    fails the transaction with the read-back. The write is reported as failed and nothing is
 *    written back.
 * 4. A reply that leaves the modem value unknown keeps the transaction open; the start-up
 *    resolution settles it.
 *
 * A QMI message (WriteKind.QMI_MESSAGE) takes the same steps with a qmi_msg target. The new
 * value is the request TLV bytes and the read-back is the response TLVs of the modem, so the
 * read-back is never compared. A success commits. A modem error fails the record with the response.
 * A refusal aborts it. A reply with no answer closes the record as failed with outcome_unknown: a
 * research write has no revert and the start-up resolution never settles it, so no record stays open.
 *
 * A write runs at once. After the begin record the write runs to its end even when the caller is
 * cancelled, so no cancel leaves an open record.
 *
 * @param send Sends one write to the bridge guarded writer.
 * @param researchOn True while the app research mode is on. It tells a refusal that the mode
 *   caused from one that the allow table caused.
 * @param nextTxn The next transaction ID for a wall-clock time. The app passes the process ID
 *   source that the enforcement runtime uses too.
 */
class GuardedResearchWriteSubmitter(
    private val journal: JournalStore,
    private val send: suspend (WriteRequest) -> BridgeReply<WriteResult>,
    private val nextTxn: (Long) -> TxnId,
    private val wallMs: () -> Long,
    private val researchOn: suspend () -> Boolean = { true },
) : ResearchWriteSubmitter {

    override suspend fun submit(request: ResearchWriteRequest): ResearchWriteOutcome {
        val previous = request.previous()
        val next = request.next()
        // From the begin record on, the write runs to its end. A cancel of the caller must not
        // leave a record open.
        return withContext(NonCancellable) { submitOpen(request.kind, request.target, previous, next) }
    }

    private suspend fun submitOpen(kind: WriteKind, target: String, previous: ByteArray?, next: ByteArray): ResearchWriteOutcome {
        val qmi = if (kind == WriteKind.QMI_MESSAGE) {
            QmiTarget.parse(target) ?: return ResearchWriteOutcome.Failed(txn = null, error = ERROR_TARGET)
        } else {
            null
        }
        val txn = begin(if (qmi != null) MECHANISM_QMI else MECHANISM, target, previous, next, revertOf = null)
            ?: return ResearchWriteOutcome.Failed(txn = null, error = ERROR_JOURNAL)
        val reply = send(if (qmi != null) qmiRequest(txn, qmi, next) else writeRequest(txn, target, next))
        return when (reply) {
            is BridgeReply.Answered -> if (qmi != null) answeredQmi(txn, reply.value) else answered(txn, next, reply.value)
            is BridgeReply.NotSent -> {
                journal.transition(txn, JournalState.ABORTED, wallMs(), abortReason = REASON_NOT_SENT)
                ResearchWriteOutcome.Failed(txn, "$REASON_NOT_SENT:${reply.reason}")
            }
            is BridgeReply.Unknown -> if (qmi != null) {
                // No revert and no settling of a research record: the record is closed now.
                journal.transition(txn, JournalState.FAILED, wallMs(), abortReason = REASON_OUTCOME_UNKNOWN)
                ResearchWriteOutcome.Failed(txn, REASON_OUTCOME_UNKNOWN)
            } else {
                ResearchWriteOutcome.Pending(txn, "$REASON_UNKNOWN:${reply.reason}")
            }
        }
    }

    override suspend fun recent(limit: Int): List<ResearchWriteRecord> {
        val wanted = limit.coerceIn(1, MAX_RECENT)
        return journal.newestFirst(wanted * SCAN_FACTOR)
            .filter { it.trigger == ResearchWriteRequest.TRIGGER && it.featureId == FEATURE_ID && it.revertOf == null }
            .take(wanted)
            .map { record ->
                ResearchWriteRecord(
                    txn = record.txnId,
                    kind = if (record.mechanism == MECHANISM_QMI) WriteKind.QMI_MESSAGE else WriteKind.NV_ITEM,
                    target = record.target,
                    startedMs = record.begunMs,
                    outcome = outcomeOf(record),
                )
            }
    }

    private suspend fun begin(mechanism: String, target: String, previous: ByteArray?, next: ByteArray?, revertOf: TxnId?): TxnId? {
        // One try. A journal that refuses the record is reported to the caller, with no second try.
        val now = wallMs()
        val txn = nextTxn(now)
        val record = JournalRecord(
            txnId = txn,
            featureId = FEATURE_ID,
            actionId = ACTION_ID,
            mechanism = mechanism,
            target = target,
            prevValue = previous?.toHex(),
            prevAbsent = previous == null,
            newValue = next?.toHex(),
            state = JournalState.BEGUN,
            trigger = ResearchWriteRequest.TRIGGER,
            revertOf = revertOf,
            begunMs = now,
        )
        return if (journal.begin(record)) txn else null
    }

    private suspend fun answered(
        txn: TxnId,
        next: ByteArray,
        result: WriteResult,
    ): ResearchWriteOutcome {
        if (result.status != WriteResult.Status.STATUS_WRITTEN) {
            val code = result.status.name.removePrefix(STATUS_PREFIX).lowercase()
            if (result.status == WriteResult.Status.STATUS_IO_ERROR) {
                journal.transition(txn, JournalState.FAILED, wallMs(), abortReason = code)
                return ResearchWriteOutcome.Failed(txn, code)
            }
            journal.transition(txn, JournalState.ABORTED, wallMs(), abortReason = code)
            return ResearchWriteOutcome.Refused(refusalOf(result.status), code, txn)
        }
        OldValueNotSaved.log(TAG, result.old_value_not_saved)
        val readBack = if (result.readback_absent) null else result.readback.toByteArray()
        if (readBack != null && readBack.contentEquals(next)) {
            journal.transition(txn, JournalState.COMMITTED, wallMs(), readback = readBack.toHex())
            return ResearchWriteOutcome.Applied(txn, readBack.toHex(), result.old_value_not_saved)
        }
        // The read-back does not match the new value. The write is reported as failed and nothing
        // is written back: the user sees the value that the modem holds.
        journal.transition(
            txn,
            JournalState.FAILED,
            wallMs(),
            readback = readBack?.toHex(),
            abortReason = REASON_READBACK_MISMATCH,
        )
        return ResearchWriteOutcome.Failed(txn, REASON_READBACK_MISMATCH, readBack?.toHex())
    }

    /** The result of one QMI write. A match of the read-back with the value does not apply. */
    private suspend fun answeredQmi(txn: TxnId, result: WriteResult): ResearchWriteOutcome {
        val response = if (result.readback_absent) null else result.readback.toByteArray().toHex()
        return when (result.status) {
            WriteResult.Status.STATUS_WRITTEN -> {
                OldValueNotSaved.log(TAG, result.old_value_not_saved)
                journal.transition(txn, JournalState.COMMITTED, wallMs(), readback = response.orEmpty())
                ResearchWriteOutcome.Applied(txn, response, result.old_value_not_saved, response)
            }
            WriteResult.Status.STATUS_IO_ERROR -> if (response.isNullOrEmpty()) {
                // The bridge got no answer from the modem, so the modem may have applied the message.
                journal.transition(txn, JournalState.FAILED, wallMs(), abortReason = REASON_OUTCOME_UNKNOWN)
                ResearchWriteOutcome.Failed(txn, REASON_OUTCOME_UNKNOWN)
            } else {
                journal.transition(txn, JournalState.FAILED, wallMs(), readback = response, abortReason = REASON_MODEM_ERROR)
                ResearchWriteOutcome.Failed(txn, REASON_MODEM_ERROR, response)
            }
            else -> {
                val code = result.status.name.removePrefix(STATUS_PREFIX).lowercase()
                journal.transition(txn, JournalState.ABORTED, wallMs(), abortReason = code)
                val reason = when {
                    result.status == WriteResult.Status.STATUS_REFUSED_NEVER_TOUCH -> RefusalReason.HARD_BAN
                    !researchOn() -> RefusalReason.LOCKED
                    else -> RefusalReason.OTHER
                }
                ResearchWriteOutcome.Refused(reason, code, txn)
            }
        }
    }

    private fun qmiRequest(txn: TxnId, target: Pair<Int, Int>, tlvs: ByteArray) = WriteRequest(
        txn_id = txn.value,
        action_id = ACTION_ID,
        qmi_msg = WriteRequest.QmiMessage(service = target.first, msg_id = target.second),
        nightjar_contract_v1_bytes = tlvs.toByteString(),
        any = true,
    )

    private fun writeRequest(txn: TxnId, target: String, next: ByteArray) = WriteRequest(
        txn_id = txn.value,
        action_id = ACTION_ID,
        efs_path = target,
        nightjar_contract_v1_bytes = next.toByteString(),
        // A research write accepts any previous value. The value that the screen read is only
        // kept in the journal record.
        any = true,
    )

    companion object {
        /** The journal feature and action of a research write. */
        const val FEATURE_ID: String = "research"
        const val ACTION_ID: String = "research_raw_write"
        const val MECHANISM: String = "efs2"
        const val MECHANISM_QMI: String = "qmi"

        const val REASON_READBACK_MISMATCH: String = "readback_mismatch"
        const val REASON_NOT_SENT: String = "not_sent"
        const val REASON_UNKNOWN: String = "value_unknown"
        const val REASON_OUTCOME_UNKNOWN: String = "outcome_unknown"
        const val REASON_MODEM_ERROR: String = "modem_error"
        const val ERROR_TARGET: String = "bad_target"
        const val ERROR_JOURNAL: String = "journal_refused"

        private const val TAG = "NjResearchWrite"
        private const val MAX_RECENT = 100
        private const val SCAN_FACTOR = 5
        private const val STATUS_PREFIX = "STATUS_"

        fun refusalOf(status: WriteResult.Status): RefusalReason = when (status) {
            WriteResult.Status.STATUS_REFUSED_NEVER_TOUCH -> RefusalReason.HARD_BAN
            else -> RefusalReason.OTHER
        }

        /** The outcome of a stored research transaction, for the list of recent writes. */
        fun outcomeOf(record: JournalRecord): ResearchWriteOutcome = when (record.state) {
            JournalState.BEGUN -> ResearchWriteOutcome.Pending(record.txnId, REASON_UNKNOWN)
            JournalState.COMMITTED ->
                if (record.mechanism == MECHANISM_QMI) {
                    ResearchWriteOutcome.Applied(record.txnId, record.readback, response = record.readback)
                } else if (record.readback != null && record.readback == record.newValue) {
                    ResearchWriteOutcome.Applied(record.txnId, record.readback)
                } else {
                    ResearchWriteOutcome.Failed(record.txnId, REASON_READBACK_MISMATCH)
                }
            JournalState.REVERTED -> ResearchWriteOutcome.Failed(record.txnId, JournalState.REVERTED.key)
            JournalState.ABORTED -> ResearchWriteOutcome.Refused(refusalOfReason(record.abortReason), record.abortReason.orEmpty(), record.txnId)
            JournalState.FAILED -> ResearchWriteOutcome.Failed(record.txnId, record.abortReason.orEmpty(), record.readback)
        }

        private fun refusalOfReason(reason: String?): RefusalReason = when (reason) {
            "refused_never_touch" -> RefusalReason.HARD_BAN
            else -> RefusalReason.OTHER
        }

        private const val HEX_DIGITS = "0123456789abcdef"

        private fun ByteArray.toHex(): String {
            val out = StringBuilder(size * 2)
            for (byte in this) {
                val value = byte.toInt() and 0xFF
                out.append(HEX_DIGITS[value ushr 4]).append(HEX_DIGITS[value and 0x0F])
            }
            return out.toString()
        }
    }
}

/**
 * [QmiWriteClient] over a [ResearchWriteSubmitter]: one QMI message is one research write with
 * a journal record. The result maps from the outcome:
 * - applied: [QmiWriteResult.Answered] with the response TLVs;
 * - a modem error: [QmiWriteResult.ModemError] with the response TLVs;
 * - a refusal: [QmiWriteResult.Refused] (the IMEI ban, research mode off, or not allowed);
 * - no answer: [QmiWriteResult.OutcomeUnknown];
 * - a write that never left the app: [QmiWriteResult.NotSent].
 */
class SubmitterQmiWriteClient(private val submitter: ResearchWriteSubmitter) : QmiWriteClient {
    override suspend fun write(service: Int, messageId: Int, tlvs: ByteArray): QmiWriteResult {
        val request = try {
            ResearchWriteRequest.qmi(service, messageId, tlvs)
        } catch (_: IllegalArgumentException) {
            return QmiWriteResult.NotSent("bad_request")
        }
        return resultOf(submitter.submit(request))
    }

    internal companion object {
        fun resultOf(outcome: ResearchWriteOutcome): QmiWriteResult = when (outcome) {
            ResearchWriteOutcome.NotAvailable -> QmiWriteResult.NotSent("not_available")
            is ResearchWriteOutcome.Applied -> QmiWriteResult.Answered(bytesOf(outcome.response))
            is ResearchWriteOutcome.Refused -> QmiWriteResult.Refused(refusalOf(outcome.reason))
            is ResearchWriteOutcome.Pending -> QmiWriteResult.OutcomeUnknown
            is ResearchWriteOutcome.Failed -> when {
                outcome.error == GuardedResearchWriteSubmitter.REASON_OUTCOME_UNKNOWN -> QmiWriteResult.OutcomeUnknown
                outcome.error == GuardedResearchWriteSubmitter.REASON_MODEM_ERROR -> QmiWriteResult.ModemError(bytesOf(outcome.response))
                else -> QmiWriteResult.NotSent(outcome.error)
            }
        }

        private fun refusalOf(reason: RefusalReason): QmiRefusal = when (reason) {
            RefusalReason.HARD_BAN -> QmiRefusal.HARD_BAN
            RefusalReason.LOCKED -> QmiRefusal.LOCKED
            RefusalReason.OTHER -> QmiRefusal.NOT_ALLOWED
        }

        /** Bytes of a hex text without spaces. An empty or odd text gives no bytes. */
        private fun bytesOf(hex: String?): ByteArray {
            if (hex == null || hex.length % 2 != 0) return ByteArray(0)
            return ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toIntOrNull(radix = 16)?.toByte() ?: return ByteArray(0)
            }
        }
    }
}
