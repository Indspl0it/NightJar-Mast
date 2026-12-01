package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.flow.Flow

/**
 * Reads the enforcement journal for the protect, incident and settings screens.
 *
 * This interface only reads. Reverts go through the enforcement journal itself.
 * Each function emits the current value first, then a new value each time the journal changes.
 *
 * @since apiLevel 1
 */
public interface JournalReader {
    /**
     * Emits the newest transactions, newest first, at most [limit] of them (capped by
     * [ReadLimits.items]).
     *
     * @throws IllegalArgumentException when [limit] is less than 1.
     * @since apiLevel 1
     */
    public fun recent(limit: Int): Flow<List<JournalRecord>>

    /**
     * Emits one transaction, or null when no transaction has [id].
     *
     * @since apiLevel 1
     */
    public fun transaction(id: TxnId): Flow<JournalRecord?>

    /**
     * Emits the transactions that the incident [id] started, oldest first, at most
     * [ReadLimits.MAX_ITEMS] of them (the oldest). Emits an empty list when there are none or the
     * incident does not exist.
     *
     * @since apiLevel 1
     */
    public fun forIncident(id: IncidentId): Flow<List<JournalRecord>>

    /**
     * Emits the committed transactions that no later transaction reverted, newest first, at most
     * [ReadLimits.MAX_ITEMS] of them (the newest). These are the changes that a revert can
     * restore.
     *
     * @since apiLevel 1
     */
    public fun revertible(): Flow<List<JournalRecord>>
}
