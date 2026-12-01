package dev.nightjar.mast.enforcement.journal

import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.R
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/**
 * The journal as the UI shows it: for each change the previous value, the new value, the
 * mechanism, the trigger, the time and the read-back result.
 *
 * Values stay as the journal holds them (lowercase hex, or absent). The screen formats them.
 */
class JournalHistory @Inject constructor(private val journal: JournalStore) {
    /** The newest [limit] entries, newest first, updated on each journal change. */
    fun observe(limit: Int = DEFAULT_PAGE): Flow<List<JournalEntry>> =
        journal.observe(limit.coerceIn(1, MAX_PAGE)).map { records -> records.map(JournalEntry::of) }

    /** One page of entries, newest first, older than [before] when it is set. */
    suspend fun page(limit: Int = DEFAULT_PAGE, before: TxnId? = null): List<JournalEntry> =
        journal.newestFirst(limit.coerceIn(1, MAX_PAGE), before).map(JournalEntry::of)

    companion object {
        /** The entries on one page. */
        const val DEFAULT_PAGE: Int = 50

        /** The most entries that one call returns. */
        const val MAX_PAGE: Int = 500
    }
}

/* How the read-back of one change ended. */
/** [label] is the string resource of the result. */
enum class ReadbackResult(val label: Int) {
    /** The value read back after the change is the new value. */
    MATCHES(R.string.enforcement_journal_readback_matches),

    /** The value read back is not the new value. */
    DIFFERS(R.string.enforcement_journal_readback_differs),

    /** There was no read-back: the change stopped before it was written, or it is not finished. */
    NONE(R.string.enforcement_journal_readback_none),
}

/** The state of one change. [label] is its string resource. */
enum class EntryStatus(val label: Int) {
    NOT_FINISHED(R.string.enforcement_journal_status_open),
    APPLIED(R.string.enforcement_journal_status_applied),
    STOPPED(R.string.enforcement_journal_status_stopped),
    FAILED(R.string.enforcement_journal_status_failed),
    /** The stock value is back: the user switched the change off, or Restore everything ran. */
    RESTORED(R.string.enforcement_journal_status_restored),
}

/**
 * One change in the journal.
 *
 * @property previousValue the value before the change, or null when [previousAbsent] or unknown.
 * @property readback the value read back after the change, when the journal has it.
 * @property timeMs the time of the last step: restored, applied, or started.
 * @property reason why the change stopped, failed or was restored, as the runtime wrote it.
 */
data class JournalEntry(
    val txn: TxnId,
    val featureId: String,
    val actionId: String,
    val mechanism: String,
    val target: String,
    val sim: SimSlot?,
    val previousValue: String?,
    val previousAbsent: Boolean,
    val newValue: String?,
    val readback: String?,
    val readbackResult: ReadbackResult,
    val status: EntryStatus,
    val trigger: String,
    val reason: String?,
    val risky: Boolean,
    val revertOf: TxnId?,
    val begunMs: Long,
    val timeMs: Long,
) {
    companion object {
        /** The entry of [record]. */
        fun of(record: JournalRecord): JournalEntry = JournalEntry(
            txn = record.txnId,
            featureId = record.featureId,
            actionId = record.actionId,
            mechanism = record.mechanism,
            target = record.target,
            sim = record.sim,
            previousValue = record.prevValue,
            previousAbsent = record.prevAbsent,
            newValue = record.newValue,
            readback = record.readback,
            readbackResult = readbackResult(record),
            status = status(record.state),
            trigger = record.trigger,
            reason = record.abortReason,
            risky = record.risky,
            revertOf = record.revertOf,
            begunMs = record.begunMs,
            timeMs = record.revertedMs ?: record.committedMs ?: record.begunMs,
        )

        private fun status(state: JournalState): EntryStatus = when (state) {
            JournalState.BEGUN -> EntryStatus.NOT_FINISHED
            JournalState.COMMITTED -> EntryStatus.APPLIED
            JournalState.ABORTED -> EntryStatus.STOPPED
            JournalState.FAILED -> EntryStatus.FAILED
            JournalState.REVERTED -> EntryStatus.RESTORED
        }

        /**
         * A committed change passed its read-back check, so it matches, also when the new value is
         * "absent" and the journal has no read-back text. A failed change did not reach the new
         * value: it differs. A stored read-back that is not the new value differs too, whatever
         * the state says. Open and stopped changes have no read-back.
         */
        private fun readbackResult(record: JournalRecord): ReadbackResult = when {
            record.state == JournalState.FAILED -> ReadbackResult.DIFFERS
            record.readback != null && record.readback != record.newValue -> ReadbackResult.DIFFERS
            record.state == JournalState.COMMITTED || record.state == JournalState.REVERTED ->
                ReadbackResult.MATCHES
            else -> ReadbackResult.NONE
        }
    }
}
