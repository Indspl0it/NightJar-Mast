package dev.nightjar.mast.enforcement.restore

import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId

/**
 * The open changes of one setting: the committed journal records that are not reverts, of one
 * feature, one action and one SIM, newest first.
 *
 * The stock value of the setting is the previous value of the oldest open record: the value that
 * the setting had before the first NightJar change that is still open. A later record that moved
 * the setting back to stock (for example, the user turned the protection off) is part of the
 * chain too, so a revert to stock never replays the records one by one: a replay would write the
 * protective value again on the way back.
 *
 * @property records the records, newest first. Never empty.
 */
class OpenChain internal constructor(val records: List<JournalRecord>) {
    init {
        require(records.isNotEmpty()) { "A chain has at least one record." }
    }

    /** The newest open record. Its new value is the value that NightJar left on the setting. */
    val newest: JournalRecord get() = records.first()

    /** The oldest open record. Its previous value is the stock value. */
    val oldest: JournalRecord get() = records.last()

    /** The setting of the chain. */
    val key: ChainKey get() = ChainKey.of(newest)

    /**
     * The open records from the newest one down to [record], newest first, or null when [record]
     * is not in the chain. Reverting [record] also reverts every newer open change of the setting.
     */
    fun from(record: JournalRecord): List<JournalRecord>? {
        val index = records.indexOfFirst { it.txnId == record.txnId }
        return if (index < 0) null else records.subList(0, index + 1)
    }

    /**
     * One record that describes the net change of [closes] (newest first): from the previous value
     * of its oldest record to the value that the newest record left. It keeps the transaction of
     * the oldest record, so the action finds the backup that it stored for that change, and a
     * provider that reads the journal sees that the requested value is that record's previous
     * value.
     */
    internal fun netRecord(closes: List<JournalRecord>): JournalRecord {
        val first = closes.last()
        return first.copy(newValue = closes.first().newValue)
    }

    companion object {
        /** The order of the journal: newest first by begin time, then by transaction. */
        val NEWEST_FIRST: Comparator<JournalRecord> = Comparator<JournalRecord> { a, b ->
            val byTime = a.begunMs.compareTo(b.begunMs)
            if (byTime != 0) byTime else java.lang.Long.compareUnsigned(a.txnId.value, b.txnId.value)
        }.reversed()

        /** True when [record] is an open change: committed and not itself a revert. */
        fun isOpen(record: JournalRecord): Boolean =
            record.state == JournalState.COMMITTED && record.revertOf == null

        /**
         * The record to revert for [record], or null when [record] is not open.
         *
         * A committed change is itself. A forward change that ended failed (the runtime ends a change
         * `failed` when the read-back is neither the new nor the previous value) can still have
         * written something. When its read-back differs from its previous value, it counts as open,
         * and the read-back is its written value: the copy is `committed` with the read-back as the
         * new value, so the revert checks and the net change work as for any committed change. It
         * keeps its abort reason, which marks it as a failed change. A failed change whose previous
         * value is not known cannot be put back and is not open. A failed record becomes `reverted`
         * after the revert, so it is open only once.
         */
        fun effective(record: JournalRecord): JournalRecord? {
            if (isOpen(record)) return record
            if (record.state != JournalState.FAILED || record.revertOf != null) return null
            val written = record.readback ?: return null
            if (record.prevValue == null && !record.prevAbsent) return null
            if (!record.prevAbsent && written == record.prevValue) return null
            return record.copy(state = JournalState.COMMITTED, newValue = written, committedMs = record.begunMs)
        }

        /** True when [record] is an open record that began as a failed change (see [effective]). */
        fun isFailedChange(record: JournalRecord): Boolean = record.abortReason != null

        /** Groups the open records in [records] (any order) by setting. Each chain is newest first. */
        fun group(records: Collection<JournalRecord>): List<OpenChain> =
            records.filter(::isOpen)
                .groupBy(ChainKey::of)
                .values
                .map { OpenChain(it.sortedWith(NEWEST_FIRST)) }
                .sortedWith(compareBy(NEWEST_FIRST) { it.newest })
    }
}

/** One setting: a feature, its action and a SIM (the device for a setting without a SIM). */
data class ChainKey(val featureId: String, val actionId: String, val sim: SimSlot) {
    companion object {
        fun of(record: JournalRecord): ChainKey =
            ChainKey(record.featureId, record.actionId, record.sim ?: SimSlot.DEVICE)
    }
}

/**
 * Reads the journal page by page, newest first, to the end. There is no record limit: a change
 * that is old is still open, and the stock value is found only at the oldest open record.
 */
internal object JournalPages {
    private const val PAGE: Int = 200

    /** Every open record in the journal. Throws when the journal cannot be read. */
    suspend fun openRecords(journal: JournalStore): List<JournalRecord> {
        val out = mutableListOf<JournalRecord>()
        forEachPage(journal) { page -> out += page.mapNotNull(OpenChain::effective) }
        return out
    }

    /** The open chain of [key], or null when the setting has no open record. Throws when the journal cannot be read. */
    suspend fun chainOf(journal: JournalStore, key: ChainKey): OpenChain? {
        val out = mutableListOf<JournalRecord>()
        forEachPage(journal) { page -> out += page.mapNotNull(OpenChain::effective).filter { ChainKey.of(it) == key } }
        return if (out.isEmpty()) null else OpenChain(out.sortedWith(OpenChain.NEWEST_FIRST))
    }

    /** Calls [block] with each page, newest first, until the journal ends. */
    suspend fun forEachPage(journal: JournalStore, block: suspend (List<JournalRecord>) -> Unit) {
        var before: TxnId? = null
        val seen = HashSet<TxnId>()
        while (true) {
            val page = journal.newestFirst(PAGE, before)
            // A page that repeats a record means the store does not move on: stop instead of looping.
            val fresh = page.filter { seen.add(it.txnId) }
            if (fresh.isEmpty()) return
            block(fresh)
            if (page.size < PAGE) return
            before = page.last().txnId
        }
    }
}
