package dev.nightjar.mast.core.api.model.entity

import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId

/**
 * One enforcement journal transaction: one change to one modem, network or location setting.
 *
 * Each record holds what a one-tap revert needs: the previous value (or the fact that there was
 * none) and the new value. Values are lower-case hexadecimal text of the raw bytes.
 *
 * @property txnId The ID of the transaction.
 * @property featureId The ID of the feature that asked for the change.
 * @property actionId The ID of the action inside that feature.
 * @property mechanism The mechanism that applied the change, for example a QMI request or a setting.
 * @property target The item that the change wrote to.
 * @property sim The SIM slot, or null when the change is not for one SIM.
 * @property prevValue The value before the change, or null when [prevAbsent] is true.
 * @property prevAbsent True when the item did not exist before the change.
 * @property newValue The value that the change wrote, or null when the change removes the item.
 * @property readback The value read back after the change, or null before the read-back.
 * @property state The state of the transaction.
 * @property trigger What started the change, for example the level, a trigger or the user.
 * @property abortReason Why the transaction stopped, or null when it did not stop.
 * @property risky True when the change can cut service and a watchdog reverts it.
 * @property watchdogUntilMs When the watchdog reverts a risky change that nobody confirmed, in UTC
 *   epoch milliseconds. Null when no watchdog runs.
 * @property revertOf The transaction that this transaction reverts, or null.
 * @property begunMs When the transaction started, in UTC epoch milliseconds.
 * @property committedMs When the transaction committed, or null.
 * @property revertedMs When a later transaction reverted this one, or null.
 * @since apiLevel 1
 */
public data class JournalRecord(
    public val txnId: TxnId,
    public val featureId: String,
    public val actionId: String,
    public val mechanism: String,
    public val target: String,
    public val sim: SimSlot? = null,
    public val prevValue: String? = null,
    public val prevAbsent: Boolean = false,
    public val newValue: String? = null,
    public val readback: String? = null,
    public val state: JournalState,
    public val trigger: String,
    public val abortReason: String? = null,
    public val risky: Boolean = false,
    public val watchdogUntilMs: Long? = null,
    public val revertOf: TxnId? = null,
    public val begunMs: Long,
    public val committedMs: Long? = null,
    public val revertedMs: Long? = null,
) {
    init {
        require(featureId.isNotEmpty()) { "A journal record needs a feature ID." }
        require(target.isNotEmpty()) { "A journal record needs a target." }
        require(!(prevAbsent && prevValue != null)) {
            "A journal record cannot have a previous value when the item did not exist before."
        }
        require(isHexOrNull(prevValue)) { "The previous value must be lower-case hexadecimal bytes." }
        require(isHexOrNull(newValue)) { "The new value must be lower-case hexadecimal bytes." }
        require(isHexOrNull(readback)) { "The read-back value must be lower-case hexadecimal bytes." }
        require(revertOf != txnId) { "A transaction cannot revert itself." }
        require(state != JournalState.COMMITTED || committedMs != null) {
            "A committed transaction needs a commit time."
        }
        require(state != JournalState.REVERTED || revertedMs != null) {
            "A reverted transaction needs a revert time."
        }
        require(state != JournalState.ABORTED || abortReason != null) {
            "An aborted transaction needs a reason."
        }
    }

    private companion object {
        val HEX_BYTES: Regex = Regex("([0-9a-f]{2})*")

        fun isHexOrNull(value: String?): Boolean = value == null || HEX_BYTES.matches(value)
    }
}
