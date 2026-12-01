package dev.nightjar.mast.enforcement.runtime

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId

/** The end of one call to [EnforcementRuntime.execute] or [EnforcementRuntime.resolve]. */
sealed interface TransactionOutcome {
    /** The setting already has the desired value. No journal record was made. */
    data object NoChange : TransactionOutcome

    /**
     * Nothing started and nothing changed: the current value is not known, the plan failed or the
     * journal refused the begin record. No journal record is open.
     */
    data class NotStarted(val reason: String) : TransactionOutcome

    /** A check refused the change, or the value changed before apply. Nothing was written. */
    data class Aborted(
        val txn: TxnId,
        val reason: String,
        val cause: RefusalCause = RefusalCause.APPLY_FAILED,
    ) : TransactionOutcome

    /**
     * The change is applied, read back and committed.
     *
     * @property readBack the value read back, in canonical form, or null when the item is absent.
     * @property oldValueNotSaved true when the old value was not saved, so a revert cannot put it back.
     */
    data class Committed(
        val txn: TxnId,
        val readBack: String?,
        val oldValueNotSaved: Boolean = false,
    ) : TransactionOutcome

    /**
     * The change did not reach the new value. The runtime reports it and writes nothing back.
     * "Restore everything" puts the stock value back from the journal.
     */
    data class Failed(val txn: TxnId, val reason: String) : TransactionOutcome

    /**
     * The runtime cannot tell what the setting holds now, so the record stays open (`begun`). The
     * start-up resolution reads the setting again and settles it.
     */
    data class Unresolved(val txn: TxnId, val reason: String) : TransactionOutcome
}

/**
 * A change that failed, for the notification "the change failed".
 *
 * @property expected the value that the change wanted, in canonical form.
 * @property actual the value read back, or null when it was absent or not known.
 */
data class ChangeNotice(
    val txn: TxnId,
    val featureId: String,
    val sim: SimSlot,
    val reason: String,
    val expected: String,
    val actual: String?,
)
