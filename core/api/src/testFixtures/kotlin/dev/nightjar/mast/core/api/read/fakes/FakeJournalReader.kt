package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.read.JournalReader
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * An in-memory [JournalReader]. It only reads: nothing here changes the radio.
 *
 * The order of transactions is the start time, then the transaction ID, so the order is stable
 * when two transactions start in the same millisecond. A transaction belongs to an incident
 * through [linkIncident]. A committed transaction is revertible when its state is still
 * [JournalState.COMMITTED], it has no revert time, and no stored transaction reverts it. A bad
 * limit throws at the call, before a flow exists.
 */
public class FakeJournalReader(
    records: List<JournalRecord> = emptyList(),
    incidentLinks: Map<IncidentId, List<TxnId>> = emptyMap(),
) : JournalReader {
    private val state = MutableStateFlow(Journal(toMap(records), incidentLinks.mapValues { it.value.distinct() }))

    override fun recent(limit: Int): Flow<List<JournalRecord>> {
        val count = ReadLimits.items(limit)
        return state.map { newestFirst(it.records.values).take(count) }.distinctUntilChanged()
    }

    override fun transaction(id: TxnId): Flow<JournalRecord?> =
        state.map { it.records[id] }.distinctUntilChanged()

    override fun forIncident(id: IncidentId): Flow<List<JournalRecord>> =
        state.map { journal ->
            val ids = journal.links[id].orEmpty()
            oldestFirst(ids.mapNotNull { journal.records[it] }).take(ReadLimits.MAX_ITEMS)
        }.distinctUntilChanged()

    override fun revertible(): Flow<List<JournalRecord>> =
        state.map { journal ->
            val reverted = journal.records.values.mapNotNull { it.revertOf }.toSet()
            newestFirst(
                journal.records.values.filter {
                    it.state == JournalState.COMMITTED && it.revertedMs == null && it.txnId !in reverted
                },
            ).take(ReadLimits.MAX_ITEMS)
        }.distinctUntilChanged()

    /** Adds [record], or replaces the stored transaction with the same ID. */
    public fun upsert(record: JournalRecord) {
        state.update { it.copy(records = it.records + (record.txnId to record)) }
    }

    /** Links transaction [txnId] to incident [incidentId]. Linking twice changes nothing. */
    public fun linkIncident(incidentId: IncidentId, txnId: TxnId) {
        state.update { journal ->
            val ids = journal.links[incidentId].orEmpty()
            if (txnId in ids) journal else journal.copy(links = journal.links + (incidentId to ids + txnId))
        }
    }

    private data class Journal(
        val records: Map<TxnId, JournalRecord>,
        val links: Map<IncidentId, List<TxnId>>,
    )

    public companion object {
        /**
         * A reader seeded with the design journal: 2G blocked on SIM 1 at 14:05 for the attack, and two
         * earlier changes.
         */
        public fun seeded(): FakeJournalReader = FakeJournalReader(
            records = DesignSeed.journal(),
            incidentLinks = mapOf(DesignSeed.ATTACK_INCIDENT to listOf(DesignSeed.BLOCK_2G_TXN)),
        )

        private fun toMap(records: List<JournalRecord>): Map<TxnId, JournalRecord> {
            val map = records.associateBy { it.txnId }
            require(map.size == records.size) { "Each transaction ID appears once." }
            return map
        }

        private val ORDER: Comparator<JournalRecord> =
            compareBy<JournalRecord> { it.begunMs }.thenBy { it.txnId.value.toULong() }

        private fun newestFirst(records: Collection<JournalRecord>): List<JournalRecord> =
            records.sortedWith(ORDER.reversed())

        private fun oldestFirst(records: Collection<JournalRecord>): List<JournalRecord> =
            records.sortedWith(ORDER)
    }
}
