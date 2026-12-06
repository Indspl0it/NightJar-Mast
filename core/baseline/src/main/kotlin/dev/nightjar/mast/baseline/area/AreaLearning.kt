package dev.nightjar.mast.baseline.area

import dev.nightjar.mast.core.api.model.AreaKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

/**
 * One day that a SIM was seen in one area, as the store keeps it.
 *
 * @property iccidHash The keyed hash of the SIM card identifier. The raw identifier never gets here.
 * @property areaKey The text form of an [AreaKey].
 * @property day The local calendar day, as the day number of the epoch (a [java.time.LocalDate] epoch day).
 */
data class AreaDay(val iccidHash: String, val areaKey: String, val day: Long) {
    // The hash is shortened so that a log line never holds the full SIM identifier hash.
    override fun toString(): String = "AreaDay(sim=…${iccidHash.takeLast(SHOWN_HASH_CHARS)}, area=$areaKey, day=$day)"

    private companion object {
        const val SHOWN_HASH_CHARS = 4
    }
}

/** The address of the saved days of one area of one SIM. */
data class AreaRef(val iccidHash: String, val areaKey: String)

/**
 * Where [AreaLearning] keeps the days. The app implements it on the `area_learning` table.
 *
 * Every function either completes in full or throws. A throw means that nothing changed. A call
 * that returns has committed its change, which survives a process kill.
 */
interface AreaLearningPersistence {
    /** Returns every saved day of the SIM with the hash [iccidHash]. */
    suspend fun loadSim(iccidHash: String): List<AreaDay>

    /**
     * In one transaction: deletes every day of each area in [deletes], then inserts each row of
     * [inserts]. A row that exists already is kept. An area with no rows is not an error.
     */
    suspend fun apply(deletes: Collection<AreaRef>, inserts: Collection<AreaDay>)

    /** Deletes every saved day of the SIM with the hash [iccidHash]. Returns the number deleted. */
    suspend fun deleteSim(iccidHash: String): Int

    /**
     * Deletes the days of every SIM that is not in [keepSims] and whose latest day is before
     * [beforeDay]. Returns the number of rows deleted.
     */
    suspend fun purge(keepSims: Collection<String>, beforeDay: Long): Int
}

/**
 * Settings of [AreaLearning].
 *
 * @property learnedDays An area is learned when the phone was seen there on this many distinct calendar days.
 * @property maxAreasPerSim The most areas that memory and the store keep for one SIM. A new area over
 *   the limit removes the area that was seen least recently.
 * @property retentionDays The days of a SIM that is not in the phone are deleted when its latest day is
 *   this old.
 */
data class AreaLearningConfig(
    val learnedDays: Int = DEFAULT_LEARNED_DAYS,
    val maxAreasPerSim: Int = DEFAULT_MAX_AREAS_PER_SIM,
    val retentionDays: Int = DEFAULT_RETENTION_DAYS,
) {
    init {
        require(learnedDays in 1..MAX_LEARNED_DAYS) { "learnedDays must be 1 to $MAX_LEARNED_DAYS: $learnedDays" }
        require(maxAreasPerSim in 2..MAX_AREAS) { "maxAreasPerSim must be 2 to $MAX_AREAS: $maxAreasPerSim" }
        require(retentionDays in 1..MAX_RETENTION_DAYS) {
            "retentionDays must be 1 to $MAX_RETENTION_DAYS: $retentionDays"
        }
    }

    companion object {
        /** The days that make an area learned. */
        const val DEFAULT_LEARNED_DAYS: Int = 3
        const val DEFAULT_MAX_AREAS_PER_SIM: Int = 1_024
        const val DEFAULT_RETENTION_DAYS: Int = 28
        private const val MAX_LEARNED_DAYS = 60
        private const val MAX_AREAS = 65_536
        private const val MAX_RETENTION_DAYS = 366
    }
}

/**
 * The learning state of one area of one SIM.
 *
 * @property area The area.
 * @property daysSeen The distinct calendar days on which the phone was seen in the area, counted up
 *   to the learning period.
 * @property learned True when [daysSeen] reached the learning period.
 * @property daysNeeded The learning period in days.
 */
data class AreaProgress(val area: AreaKey, val daysSeen: Int, val learned: Boolean, val daysNeeded: Int)

/**
 * Counts how many distinct calendar days the phone was seen in each area, for each SIM. An area is
 * learned after [AreaLearningConfig.learnedDays] days.
 *
 * - The count depends only on days. Open incidents, quiet hours and gaps in monitoring never change
 *   it.
 * - A visit is noted under every key that the caller passes. The caller passes the GPS area and the
 *   tower area when it knows both, so that an area stays learned when GPS is lost later and the
 *   tower key is the only one left. The first key is the primary one: it is the one that
 *   [observe] reports.
 * - The day is the local calendar day at the time of the visit, so a visit before and a visit after
 *   midnight are two days. A clock before 2020 or after the year 2100 gives no day and notes nothing.
 * - A learned area stays learned. Moving to a new area starts that area at day 1 and leaves the other
 *   areas as they are. An area keeps only its first [AreaLearningConfig.learnedDays] days, so the store
 *   stays small. After a restart the recency of an area is its last kept day, which only affects which
 *   area leaves first when a SIM has more than [AreaLearningConfig.maxAreasPerSim] areas.
 * - Unknown never reads as learned: [progress] gives null until the saved days of the SIM were read.
 *
 * Durability: a new day is written to the store at once, in the same call, so a process kill loses
 * none. A write that fails stays on a list and the next call writes it again (no timer). Memory
 * stays correct while writes fail.
 *
 * Concurrency: one short lock guards memory. It is never held during I/O. Writes are ordered by a
 * separate mutex that guards no memory state. This class is safe to call from many threads and
 * coroutines.
 *
 * @param persistence Where the days are saved.
 * @param zone The local time zone, read at each visit so a zone change applies at once.
 */
class AreaLearning(
    private val persistence: AreaLearningPersistence,
    private val zone: () -> ZoneId,
    private val config: AreaLearningConfig = AreaLearningConfig(),
) {
    private class AreaState(var lastDay: Long, var seq: Long) {
        val days = HashSet<Long>()
    }

    private class SimState {
        val areas = HashMap<String, AreaState>()
        var loaded = false
    }

    private val lock = Any()
    private val sims = HashMap<String, SimState>()
    private var seq = 0L

    // Writes that did not work yet. Guarded by lock.
    private val unsavedInserts = LinkedHashSet<AreaDay>()
    private val unsavedDeletes = LinkedHashSet<AreaRef>()
    private val unsavedSimDeletes = LinkedHashSet<String>()

    private val flushMutex = Mutex()
    private val loadFailures = AtomicLong()
    private val saveFailures = AtomicLong()
    private val invalidRows = AtomicLong()

    /** Reads of the saved days that the store refused. */
    val loadFailureCount: Long get() = loadFailures.get()

    /** Writes that the store refused. */
    val saveFailureCount: Long get() = saveFailures.get()

    /** Saved rows that were not valid and were left out. */
    val invalidRowCount: Long get() = invalidRows.get()

    /**
     * Notes that the SIM [iccidHash] was seen at [nowMs] in each of [areas], and returns the state of
     * the first one. Returns null when [areas] is empty, when the clock is not plausible, or when the
     * saved days of the SIM could not be read yet (the next call reads them again).
     */
    suspend fun observe(iccidHash: String, nowMs: Long, areas: List<AreaKey>): AreaProgress? {
        val primary = areas.firstOrNull() ?: return null
        val day = dayOf(nowMs) ?: return null
        val loaded = ensureLoaded(iccidHash)
        val changed = synchronized(lock) { noteLocked(iccidHash, day, areas) }
        if (changed || hasUnsaved()) flush()
        return if (loaded) progress(iccidHash, primary) else null
    }

    /**
     * The state of [area] for the SIM [iccidHash] now, or null when [area] is null or the saved days
     * of the SIM were not read. A SIM with no days in the area has 0 days and is not learned.
     */
    fun progress(iccidHash: String, area: AreaKey?): AreaProgress? = synchronized(lock) {
        if (area == null) return@synchronized null
        val state = sims[iccidHash]?.takeIf { it.loaded } ?: return@synchronized null
        val seen = state.areas[area.text]?.days?.size ?: 0
        AreaProgress(
            area = area,
            daysSeen = minOf(seen, config.learnedDays),
            learned = seen >= config.learnedDays,
            daysNeeded = config.learnedDays,
        )
    }

    /**
     * Forgets the days of the SIM [iccidHash], in memory and in the store. A delete that fails is
     * written again by the next call.
     */
    suspend fun reset(iccidHash: String) {
        synchronized(lock) {
            sims.remove(iccidHash)
            unsavedInserts.removeAll { it.iccidHash == iccidHash }
            unsavedDeletes.removeAll { it.iccidHash == iccidHash }
            unsavedSimDeletes.add(iccidHash)
        }
        flush()
    }

    /**
     * Applies a change of the SIMs in the phone: a SIM that left leaves memory (its saved days stay
     * until they are [AreaLearningConfig.retentionDays] old), and the saved days of the SIMs that
     * left and are that old are deleted. Returns false when the delete failed.
     */
    suspend fun simsChanged(currentSims: Set<String>, nowMs: Long): Boolean {
        synchronized(lock) {
            sims.keys.retainAll(currentSims)
            unsavedInserts.removeAll { it.iccidHash !in currentSims }
            unsavedDeletes.removeAll { it.iccidHash !in currentSims }
        }
        val today = dayOf(nowMs) ?: return true
        return try {
            persistence.purge(currentSims, today - config.retentionDays)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            saveFailures.incrementAndGet()
            false
        }
    }

    private fun hasUnsaved(): Boolean = synchronized(lock) {
        unsavedInserts.isNotEmpty() || unsavedDeletes.isNotEmpty() || unsavedSimDeletes.isNotEmpty()
    }

    /**
     * The local calendar day of [nowMs] as an epoch day number, or null when the clock is not
     * plausible. A caller uses it to skip a call that cannot change anything on the same day.
     */
    fun dayOf(nowMs: Long): Long? {
        if (nowMs < MIN_PLAUSIBLE_MS || nowMs > MAX_PLAUSIBLE_MS) return null
        return try {
            Instant.ofEpochMilli(nowMs).atZone(zone()).toLocalDate().toEpochDay()
        } catch (e: DateTimeException) {
            null
        }
    }

    /** Reads the saved days of the SIM once. Returns true when memory holds them. */
    private suspend fun ensureLoaded(iccidHash: String): Boolean {
        if (synchronized(lock) { sims[iccidHash]?.loaded == true }) return true
        // A reset whose delete is not written yet: the saved rows are old. Finish the delete first.
        // While it fails, the saved rows cannot be trusted, so nothing is read.
        if (synchronized(lock) { iccidHash in unsavedSimDeletes }) {
            flush()
            if (synchronized(lock) { iccidHash in unsavedSimDeletes }) return false
        }
        val rows = try {
            persistence.loadSim(iccidHash)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadFailures.incrementAndGet()
            return false
        }
        synchronized(lock) {
            val state = sims.getOrPut(iccidHash) { SimState() }
            if (state.loaded) return true
            for (row in rows.sortedBy { it.day }) {
                val valid = row.iccidHash == iccidHash && AreaKey.parse(row.areaKey) != null
                if (!valid) {
                    invalidRows.incrementAndGet()
                    continue
                }
                addDay(state, row.areaKey, row.day)
            }
            state.loaded = true
        }
        return true
    }

    // Called with the lock held. Returns true when a write is queued.
    private fun noteLocked(iccidHash: String, day: Long, areas: List<AreaKey>): Boolean {
        val state = sims.getOrPut(iccidHash) { SimState() }
        var queued = false
        val touched = HashSet<String>()
        for (area in areas) {
            if (!touched.add(area.text)) continue
            if (addDay(state, area.text, day)) {
                unsavedInserts.add(AreaDay(iccidHash, area.text, day))
                queued = true
            }
        }
        // The areas of this call stay. A new area over the limit removes the area seen least recently.
        while (state.areas.size > config.maxAreasPerSim) {
            val oldest = state.areas.entries
                .filter { it.key !in touched }
                .minWithOrNull(compareBy({ it.value.lastDay }, { it.value.seq }))
                ?: break
            state.areas.remove(oldest.key)
            unsavedInserts.removeAll { it.iccidHash == iccidHash && it.areaKey == oldest.key }
            unsavedDeletes.add(AreaRef(iccidHash, oldest.key))
            queued = true
        }
        return queued
    }

    // Called with the lock held. Returns true when [day] is a new day of the area that the store
    // must hold. An area that has the full count keeps no more days.
    private fun addDay(state: SimState, areaText: String, day: Long): Boolean {
        val area = state.areas.getOrPut(areaText) { AreaState(lastDay = day, seq = ++seq) }
        area.seq = ++seq
        if (day > area.lastDay) area.lastDay = day
        if (day in area.days || area.days.size >= config.learnedDays) return false
        area.days.add(day)
        return true
    }

    /** Writes what waits for a write. One write at a time, in the order of the calls. */
    private suspend fun flush() = flushMutex.withLock {
        val simDeletes: List<String>
        val deletes: List<AreaRef>
        val inserts: List<AreaDay>
        synchronized(lock) {
            simDeletes = unsavedSimDeletes.toList()
            deletes = unsavedDeletes.toList()
            inserts = unsavedInserts.toList()
        }
        for (hash in simDeletes) {
            try {
                persistence.deleteSim(hash)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                saveFailures.incrementAndGet()
                return@withLock
            }
            synchronized(lock) { unsavedSimDeletes.remove(hash) }
        }
        if (deletes.isEmpty() && inserts.isEmpty()) return@withLock
        try {
            persistence.apply(deletes, inserts)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            saveFailures.incrementAndGet()
            return@withLock
        }
        synchronized(lock) {
            unsavedDeletes.removeAll(deletes.toSet())
            unsavedInserts.removeAll(inserts.toSet())
        }
    }

    companion object {
        /** 2020-01-01 UTC. An earlier clock is not set yet. */
        const val MIN_PLAUSIBLE_MS: Long = 1_577_836_800_000L

        /** 2100-01-01 UTC. */
        const val MAX_PLAUSIBLE_MS: Long = 4_102_444_800_000L
    }
}
