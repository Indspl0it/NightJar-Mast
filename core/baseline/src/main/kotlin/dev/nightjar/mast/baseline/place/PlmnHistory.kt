package dev.nightjar.mast.baseline.place

import dev.nightjar.mast.dal.api.model.Plmn
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.util.TreeSet

/**
 * One saved history entry: the local days on which one SIM was served by one network.
 *
 * @property iccidHash the keyed hash of the SIM card identifier.
 * @property plmn the network.
 * @property epochDays the local days, as days since 1970-01-01.
 */
data class PlmnHistoryEntry(val iccidHash: String, val plmn: Plmn, val epochDays: Set<Long>)

/**
 * Counts, for each SIM and network, the distinct local days on which the network served the SIM.
 *
 * A day is the local calendar day of [LocalZone] at the time of the sample, so a day in a new
 * place counts by the local clock there. Memory is bounded: each pair keeps its [MAX_DAYS] newest
 * days, and at most [maxPairs] pairs are kept; over the limit the pair updated longest ago goes.
 *
 * Thread-safe.
 */
class PlmnHistory(
    private val zone: () -> ZoneId,
    private val maxPairs: Int = DEFAULT_MAX_PAIRS,
) {
    init {
        require(maxPairs >= 1) { "The pair limit must be 1 or more: $maxPairs" }
    }

    private data class SimNetwork(val iccidHash: String, val plmn: Plmn)

    private val lock = Any()

    // Access order: the first pair is the pair updated longest ago.
    private val days = LinkedHashMap<SimNetwork, TreeSet<Long>>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    // Guarded by lock.
    private var evicted = 0L

    /**
     * The pairs removed because of the pair limit. A removed network has no history again, so its
     * re-read and identity baselines are learning, which is the safe side.
     */
    val evictedPairs: Long
        get() = synchronized(lock) { evicted }

    /** Records that [plmn] served the SIM [iccidHash] at [atMs] (UTC epoch milliseconds). */
    fun record(iccidHash: String, plmn: Plmn, atMs: Long) {
        require(iccidHash.isNotBlank()) { "A SIM identity hash cannot be blank" }
        val day = localDay(atMs) ?: return
        synchronized(lock) {
            val set = days.getOrPut(SimNetwork(iccidHash, plmn)) { TreeSet() }
            set += day
            while (set.size > MAX_DAYS) set.pollFirst()
            trim()
        }
    }

    /** The distinct local days on which [plmn] served the SIM [iccidHash]. */
    fun daysOn(iccidHash: String, plmn: Plmn): Int = synchronized(lock) {
        // A read must not change the eviction order.
        days.entries.firstOrNull { it.key == SimNetwork(iccidHash, plmn) }?.value?.size ?: 0
    }

    /** Forgets every network of the SIM [iccidHash], for example after a SIM change or a reset. */
    fun removeSim(iccidHash: String): Int = synchronized(lock) {
        val gone = days.keys.filter { it.iccidHash == iccidHash }
        gone.forEach { days.remove(it) }
        gone.size
    }

    /** Every entry, for saving, ordered by SIM hash and network. */
    fun entries(): List<PlmnHistoryEntry> = synchronized(lock) {
        days.entries
            .map { PlmnHistoryEntry(it.key.iccidHash, it.key.plmn, it.value.toSortedSet()) }
            .sortedWith(compareBy<PlmnHistoryEntry> { it.iccidHash }.thenBy { it.plmn.toString() })
    }

    /**
     * Merges saved [entries] with what is held. Days outside the plausible range and blank hashes
     * are skipped. Returns the number of entries used.
     */
    fun restore(entries: Collection<PlmnHistoryEntry>): Int = synchronized(lock) {
        var used = 0
        for (entry in entries) {
            if (entry.iccidHash.isBlank()) continue
            val valid = entry.epochDays.filter { it in MIN_EPOCH_DAY..MAX_EPOCH_DAY }
            if (valid.isEmpty()) continue
            val set = days.getOrPut(SimNetwork(entry.iccidHash, entry.plmn)) { TreeSet() }
            set += valid
            while (set.size > MAX_DAYS) set.pollFirst()
            used++
        }
        trim()
        used
    }

    private fun localDay(atMs: Long): Long? {
        val day = try {
            Instant.ofEpochMilli(atMs).atZone(zone()).toLocalDate().toEpochDay()
        } catch (_: DateTimeException) {
            return null
        }
        return day.takeIf { it in MIN_EPOCH_DAY..MAX_EPOCH_DAY }
    }

    private fun trim() {
        while (days.size > maxPairs) {
            val oldest = days.keys.firstOrNull() ?: return
            days.remove(oldest)
            evicted++
        }
    }

    companion object {
        /** The newest days kept per pair: 28, the weeks the baseline keeps. */
        const val MAX_DAYS: Int = 28

        /** The default pair limit. */
        const val DEFAULT_MAX_PAIRS: Int = 256

        /** 2000-01-01: an earlier day comes from a clock that is not set. */
        const val MIN_EPOCH_DAY: Long = 10_957L

        /** 2200-01-01: a later day comes from a clock that is wrong. */
        const val MAX_EPOCH_DAY: Long = 84_006L

        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
    }
}
