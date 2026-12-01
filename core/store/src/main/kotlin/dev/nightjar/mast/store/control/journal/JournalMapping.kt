package dev.nightjar.mast.store.control.journal

import dev.nightjar.mast.core.api.action.CanonicalValue
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.JournalRow

/**
 * Maps a [JournalRecord] to a `journal` row and back.
 *
 * Values are lower-case hexadecimal text in the record and raw bytes in the row. The SIM slot index
 * is stored as is (-1 is the device). Transaction IDs are unsigned decimal text in the row.
 */
internal object JournalMapping {
    private const val HEX_RADIX: Int = 16
    private const val NIBBLE_BITS: Int = 4

    fun toRow(record: JournalRecord): JournalRow = JournalRow(
        txnId = record.txnId.toText(),
        featureId = record.featureId,
        actionId = record.actionId,
        mechanism = record.mechanism,
        target = record.target,
        simId = record.sim?.index?.toLong(),
        prevValue = record.prevValue?.let { Blob.of(hexToBytes(it)) },
        prevAbsent = record.prevAbsent,
        newValue = record.newValue?.let { Blob.of(hexToBytes(it)) },
        readback = record.readback?.let { Blob.of(hexToBytes(it)) },
        state = record.state.key,
        trigger = record.trigger,
        abortReason = record.abortReason,
        risky = record.risky,
        watchdogUntilMs = record.watchdogUntilMs,
        revertOfTxn = record.revertOf?.toText(),
        begunMs = record.begunMs,
        committedMs = record.committedMs,
        revertedMs = record.revertedMs,
    )

    /**
     * The record of [row].
     *
     * @throws IllegalStateException when the row cannot be a valid record: a bad txn ID, an
     *   unknown state, a SIM index out of range, or values that break the record rules.
     */
    fun toRecord(row: JournalRow): JournalRecord {
        val txn = TxnId.parse(row.txnId) ?: corrupt(row, "txn id")
        val state = JournalState.fromKey(row.state) ?: corrupt(row, "state")
        val revertOf = row.revertOfTxn?.let { TxnId.parse(it) ?: corrupt(row, "revert id") }
        val sim = row.simId?.let { id ->
            if (id < Int.MIN_VALUE || id > Int.MAX_VALUE) corrupt(row, "SIM index")
            try {
                SimSlot(id.toInt())
            } catch (e: IllegalArgumentException) {
                corrupt(row, "SIM index")
            }
        }
        return try {
            JournalRecord(
                txnId = txn,
                featureId = row.featureId,
                actionId = row.actionId,
                mechanism = row.mechanism,
                target = row.target,
                sim = sim,
                prevValue = row.prevValue?.let { CanonicalValue.ofBytes(it.toByteArray()) },
                prevAbsent = row.prevAbsent,
                newValue = row.newValue?.let { CanonicalValue.ofBytes(it.toByteArray()) },
                readback = row.readback?.let { CanonicalValue.ofBytes(it.toByteArray()) },
                state = state,
                trigger = row.trigger,
                abortReason = row.abortReason,
                risky = row.risky,
                watchdogUntilMs = row.watchdogUntilMs,
                revertOf = revertOf,
                begunMs = row.begunMs,
                committedMs = row.committedMs,
                revertedMs = row.revertedMs,
            )
        } catch (e: IllegalArgumentException) {
            corrupt(row, e.message ?: "record rules")
        }
    }

    /** The bytes of lower-case hexadecimal [hex]. The record checks the form before this runs. */
    fun hexToBytes(hex: String): ByteArray {
        require(CanonicalValue.isHexBytes(hex)) { "Not lower-case hexadecimal bytes." }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val high = Character.digit(hex[i * 2], HEX_RADIX)
            val low = Character.digit(hex[i * 2 + 1], HEX_RADIX)
            out[i] = ((high shl NIBBLE_BITS) or low).toByte()
        }
        return out
    }

    private fun corrupt(row: JournalRow, what: String): Nothing =
        throw IllegalStateException("Journal row ${row.txnId.take(24)} is not valid: $what")
}
