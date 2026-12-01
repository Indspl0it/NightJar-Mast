package dev.nightjar.mast.detection.runtime.checkpoint

import dev.nightjar.mast.detection.runtime.exec.AnalyzerState
import dev.nightjar.mast.detection.runtime.exec.MonotonicClock
import dev.nightjar.mast.detection.runtime.exec.WallClock
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Why a saved state was not restored.
 */
enum class RestoreDrop {
    /** No active analyzer has this ID. */
    UNKNOWN_ANALYZER,

    /** The state was made by another descriptor version. */
    OTHER_VERSION,

    /** The bytes are not a valid checkpoint. */
    UNREADABLE,

    /** The phone restarted since the save, so the saved times are from another clock. */
    REBOOTED,

    /** The save is older than [CheckpointConfig.maxRestoreAgeNs]: too many events were not seen. */
    TOO_OLD,
}

/**
 * The result of one restore.
 *
 * @property states the states to give the lane, by analyzer ID.
 * @property dropped the saved states that were not restored, by analyzer ID, with the reason.
 * @property storeFailed true when the store could not be read. The lane then starts from first states.
 * @property fromHistory the analyzers whose state is only the saved history, because their
 *   checkpoint was dropped or missing. Their machine state starts empty.
 * @property historyDropped the saved histories that were not used, by analyzer ID, with the reason.
 * @property historyStoreFailed true when the history store could not be read.
 */
data class RestoreResult(
    val states: Map<String, AnalyzerState>,
    val dropped: Map<String, RestoreDrop>,
    val storeFailed: Boolean = false,
    val fromHistory: Set<String> = emptySet(),
    val historyDropped: Map<String, HistoryDrop> = emptyMap(),
    val historyStoreFailed: Boolean = false,
)

/**
 * The result of one save.
 *
 * @property written the records written.
 * @property deleted the records removed, because their analyzer had no state to keep.
 * @property tooLarge the analyzers left out because their state is larger than the format allows.
 * @property storeFailed true when a store call failed. The next save tries again.
 * @property historyWritten the histories written. A history that did not change since the last
 *   write is not written again.
 * @property historyTooLarge the histories left out because they are larger than [MAX_HISTORY_BYTES].
 */
data class SaveResult(
    val written: Int,
    val deleted: Int,
    val tooLarge: Int,
    val storeFailed: Boolean,
    val historyWritten: Int = 0,
    val historyTooLarge: Int = 0,
)

/**
 * The checkpoint settings.
 *
 * @property maxRestoreAgeNs the oldest save that is restored: 10 minutes. The app did not see the
 *   events of the time it was stopped, so an older state would continue a machine over a long gap.
 */
data class CheckpointConfig(
    val maxRestoreAgeNs: Long = DEFAULT_MAX_RESTORE_AGE_NS,
) {
    init {
        require(maxRestoreAgeNs > 0) { "The restore age must be positive: $maxRestoreAgeNs" }
    }

    companion object {
        /** 10 minutes. */
        const val DEFAULT_MAX_RESTORE_AGE_NS: Long = 600_000_000_000L
    }
}

/** The checkpoint counters. */
data class CheckpointStats(
    val saves: Long,
    val written: Long,
    val saveFailures: Long,
    val restores: Long,
    val restored: Long,
    val restoreDrops: Long,
    val restoreFailures: Long,
    val historyWritten: Long = 0,
    val historyRestored: Long = 0,
    val historyDrops: Long = 0,
    val historyFailures: Long = 0,
)

/**
 * Saves analyzer states to a [CheckpointStore] and restores them after an app restart.
 *
 * A restored state continues where the analyzer stopped: a sequence analyzer in its middle state
 * takes its next transition on the next event. A state is restored only when its analyzer is active
 * with the same descriptor version, its bytes decode, the phone did not restart since the save, and
 * the save is not older than [CheckpointConfig.maxRestoreAgeNs]. Every other saved state is dropped
 * and the analyzer starts from its first state, which never invents a step it did not see. A
 * restart of the phone is found when the elapsed clock is behind the save, or when the elapsed
 * clock and the wall clock disagree on the time since the save by more than 60 s.
 *
 * Saves are deterministic: records go out in analyzer ID order, and the same states give the same
 * bytes. Store failures never stop the runtime: they are counted, and the next save tries again.
 *
 * History: an analyzer that implements [HistoryAnalyzer] has its long-lived history saved next to its
 * checkpoint, in the [HistoryStore]. A history is written only when its bytes changed since the last
 * write, in one batch with the checkpoint, so a save that changes nothing writes nothing. A save never
 * removes a history: an analyzer that has no state now (its lane started again) keeps its history. At
 * a restore, an analyzer with no restored checkpoint gets a state that holds its history and an
 * empty machine state. A history that is damaged, too large or of another version is not used, and is
 * reported through [onHistoryDrop]. A history store that fails never stops the checkpoint.
 *
 * Thread-safe: the counters are atomic, the last written histories are kept in a concurrent map, and
 * each call works on its own arguments. Two saves at the same time can write the same history twice;
 * the next change writes the newest one.
 *
 * @param versions the descriptor version of each active analyzer, by ID.
 * @param history where histories are kept, or null for no history.
 * @param historyAnalyzers the analyzers that keep history, by ID. See [historyAnalyzersOf].
 * @param onHistoryDrop called for each history that was dropped. It must not block.
 */
class AnalyzerCheckpointer(
    private val store: CheckpointStore,
    private val versions: Map<String, Int>,
    private val clock: MonotonicClock,
    private val wallClock: WallClock,
    private val config: CheckpointConfig = CheckpointConfig(),
    private val history: HistoryStore? = null,
    private val historyAnalyzers: Map<String, HistoryAnalyzer> = emptyMap(),
    private val onHistoryDrop: (HistoryDropReport) -> Unit = {},
) {
    // The bytes last written or last read, by analyzer ID and lane, so an unchanged history is not
    // written again. Only an entry whose store call succeeded is set.
    private val lastHistory = ConcurrentHashMap<Pair<String, Int>, ByteArray>()
    private val historyWrittenCount = AtomicLong()
    private val historyRestoredCount = AtomicLong()
    private val historyDropCount = AtomicLong()
    private val historyFailureCount = AtomicLong()
    private val saves = AtomicLong()
    private val written = AtomicLong()
    private val saveFailures = AtomicLong()
    private val restores = AtomicLong()
    private val restored = AtomicLong()
    private val restoreDrops = AtomicLong()
    private val restoreFailures = AtomicLong()

    /** The counters now. */
    fun stats(): CheckpointStats = CheckpointStats(
        saves = saves.get(),
        written = written.get(),
        saveFailures = saveFailures.get(),
        restores = restores.get(),
        restored = restored.get(),
        restoreDrops = restoreDrops.get(),
        restoreFailures = restoreFailures.get(),
        historyWritten = historyWrittenCount.get(),
        historyRestored = historyRestoredCount.get(),
        historyDrops = historyDropCount.get(),
        historyFailures = historyFailureCount.get(),
    )

    /**
     * Saves [snapshots]. For each lane it writes every state and removes the record of each active
     * analyzer that has no state now, so a state that started again is not restored later.
     */
    suspend fun save(snapshots: Collection<LaneSnapshot>): SaveResult {
        saves.incrementAndGet()
        val nowNs = clock.elapsedNanos()
        val nowMs = wallClock.nowMillis()
        val records = ArrayList<CheckpointRecord>()
        val removals = ArrayList<Pair<String, Int>>()
        var tooLarge = 0
        for (lane in snapshots.sortedBy { it.simIndex }) {
            for ((id, state) in lane.states.toSortedMap()) {
                val version = versions[id] ?: continue
                val bytes = try {
                    CheckpointCodec.encode(state, nowNs)
                } catch (_: IllegalArgumentException) {
                    tooLarge++
                    removals += id to lane.simIndex
                    continue
                }
                records += CheckpointRecord(id, lane.simIndex, version, bytes, lane.lastSeq, nowMs)
            }
            for (id in lane.activeIds.sorted()) {
                if (id !in lane.states) removals += id to lane.simIndex
            }
        }
        var failed = false
        var deleted = 0
        var writtenNow = 0
        try {
            if (records.isNotEmpty()) store.write(records)
            writtenNow = records.size
            written.addAndGet(records.size.toLong())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
        for ((id, sim) in removals) {
            try {
                store.delete(id, sim)
                deleted++
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            }
        }
        if (failed) saveFailures.incrementAndGet()
        val saved = saveHistory(snapshots, nowMs)
        return SaveResult(
            written = writtenNow,
            deleted = deleted,
            tooLarge = tooLarge,
            storeFailed = failed,
            historyWritten = saved.written,
            historyTooLarge = saved.tooLarge,
        )
    }

    private class HistorySave(val written: Int, val tooLarge: Int)

    /**
     * Writes the histories that changed, in one batch. A state that has no history, or that does not
     * parse, writes nothing and removes nothing: the history of an earlier save stays.
     */
    private suspend fun saveHistory(snapshots: Collection<LaneSnapshot>, nowMs: Long): HistorySave {
        val store = history ?: return HistorySave(0, 0)
        if (historyAnalyzers.isEmpty()) return HistorySave(0, 0)
        val changed = ArrayList<Pair<HistoryRecord, ByteArray>>()
        var tooLarge = 0
        for (lane in snapshots.sortedBy { it.simIndex }) {
            for ((id, state) in lane.states.toSortedMap()) {
                val analyzer = historyAnalyzers[id] ?: continue
                if (state !is AnalyzerState.Kotlin) continue
                val bytes = try {
                    analyzer.exportHistory(state.bytes)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } ?: continue
                if (bytes.size > MAX_HISTORY_BYTES) {
                    tooLarge++
                    historyDropCount.incrementAndGet()
                    onHistoryDrop(HistoryDropReport(id, lane.simIndex, HistoryDrop.TOO_LARGE, bytes.size))
                    continue
                }
                val key = id to lane.simIndex
                if (lastHistory[key]?.contentEquals(bytes) == true) continue
                changed += HistoryRecord(id, lane.simIndex, analyzer.historyVersion, bytes, nowMs) to bytes
            }
        }
        if (changed.isEmpty()) return HistorySave(0, tooLarge)
        return try {
            store.write(changed.map { it.first })
            for ((record, bytes) in changed) lastHistory[record.analyzerId to record.simIndex] = bytes
            historyWrittenCount.addAndGet(changed.size.toLong())
            HistorySave(changed.size, tooLarge)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            historyFailureCount.incrementAndGet()
            HistorySave(0, tooLarge)
        }
    }

    /** The saved states of lane [simIndex] that may continue now. See the class comment. */
    suspend fun restore(simIndex: Int): RestoreResult {
        restores.incrementAndGet()
        val records = try {
            store.read(simIndex)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            restoreFailures.incrementAndGet()
            // The checkpoints are lost for this start, but the history can still come back.
            val states = LinkedHashMap<String, AnalyzerState>()
            val fromHistory = LinkedHashSet<String>()
            val historyDropped = LinkedHashMap<String, HistoryDrop>()
            val historyFailed = restoreHistory(simIndex, states, fromHistory, historyDropped)
            return RestoreResult(states, emptyMap(), true, fromHistory, historyDropped, historyFailed)
        }
        val nowNs = clock.elapsedNanos()
        val nowMs = wallClock.nowMillis()
        val states = LinkedHashMap<String, AnalyzerState>()
        val dropped = LinkedHashMap<String, RestoreDrop>()
        for (record in records.filter { it.simIndex == simIndex }.sortedBy { it.analyzerId }) {
            when (val outcome = check(record, nowNs, nowMs)) {
                is RestoreDrop -> dropped[record.analyzerId] = outcome
                is DecodedCheckpoint -> states[record.analyzerId] = outcome.state
            }
        }
        restored.addAndGet(states.size.toLong())
        restoreDrops.addAndGet(dropped.size.toLong())
        val fromHistory = LinkedHashSet<String>()
        val historyDropped = LinkedHashMap<String, HistoryDrop>()
        val historyFailed = restoreHistory(simIndex, states, fromHistory, historyDropped)
        return RestoreResult(states, dropped, false, fromHistory, historyDropped, historyFailed)
    }

    /**
     * Adds a state from the saved history for each analyzer that has no restored checkpoint. Returns
     * true when the history store could not be read. A history row that cannot be used because it
     * is damaged or too large is removed, so it is reported one time.
     */
    private suspend fun restoreHistory(
        simIndex: Int,
        states: MutableMap<String, AnalyzerState>,
        fromHistory: MutableSet<String>,
        dropped: MutableMap<String, HistoryDrop>,
    ): Boolean {
        val store = history ?: return false
        if (historyAnalyzers.isEmpty()) return false
        val records = try {
            store.read(simIndex)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            historyFailureCount.incrementAndGet()
            onHistoryDrop(HistoryDropReport(null, simIndex, HistoryDrop.STORE_FAILED))
            return true
        }
        for (record in records.filter { it.simIndex == simIndex }.sortedBy { it.analyzerId }) {
            val id = record.analyzerId
            val analyzer = historyAnalyzers[id]
            val reason = when {
                analyzer == null -> HistoryDrop.UNKNOWN_ANALYZER
                record.historyVersion != analyzer.historyVersion -> HistoryDrop.OTHER_VERSION
                record.payload.size > MAX_HISTORY_BYTES -> HistoryDrop.TOO_LARGE
                else -> null
            }
            var drop = reason
            var state: ByteArray? = null
            if (drop == null && analyzer != null) {
                state = try {
                    analyzer.importHistory(record.payload)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (state == null) drop = HistoryDrop.UNREADABLE
            }
            if (drop != null) {
                dropped[id] = drop
                historyDropCount.incrementAndGet()
                onHistoryDrop(HistoryDropReport(id, simIndex, drop, record.payload.size))
                if (drop == HistoryDrop.UNREADABLE || drop == HistoryDrop.TOO_LARGE) removeHistory(id, simIndex, store)
                continue
            }
            // The bytes are known: an unchanged history is not written again at the next save.
            lastHistory[id to simIndex] = record.payload.copyOf()
            // A restored checkpoint holds the same history already, and the machine state with it.
            if (id in states) continue
            if (state != null) {
                states[id] = AnalyzerState.Kotlin(state, emptyList())
                fromHistory += id
                historyRestoredCount.incrementAndGet()
            }
        }
        return false
    }

    private suspend fun removeHistory(id: String, simIndex: Int, store: HistoryStore) {
        try {
            store.delete(id, simIndex)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            historyFailureCount.incrementAndGet()
        }
    }

    /** The decoded checkpoint of [record] when it may continue, else the reason it may not. */
    private fun check(record: CheckpointRecord, nowNs: Long, nowMs: Long): Any {
        val version = versions[record.analyzerId] ?: return RestoreDrop.UNKNOWN_ANALYZER
        if (version != record.analyzerVersion) return RestoreDrop.OTHER_VERSION
        val decoded = CheckpointCodec.decode(record.state) ?: return RestoreDrop.UNREADABLE
        if (decoded.savedElapsedNs > nowNs) return RestoreDrop.REBOOTED
        val elapsedNs = nowNs - decoded.savedElapsedNs
        // After a restart the elapsed clock starts again from zero. When the phone has run longer
        // since then than before the save, only the wall clock shows the restart: the two clocks
        // then disagree on the time since the save. A wall clock that the user changed gives the
        // same answer, which only drops the state.
        val wallMs = nowMs - record.checkpointMs
        if (wallMs < 0 || wallMs > Long.MAX_VALUE / NANOS_PER_MILLI) return RestoreDrop.REBOOTED
        val wallNs = wallMs * NANOS_PER_MILLI
        if (abs(wallNs - elapsedNs) > CLOCK_AGREEMENT_NS) return RestoreDrop.REBOOTED
        if (elapsedNs > config.maxRestoreAgeNs) return RestoreDrop.TOO_OLD
        return decoded
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L

        /** How far the wall clock and the elapsed clock may disagree on the time since a save: 60 s. */
        const val CLOCK_AGREEMENT_NS = 60_000_000_000L
    }
}
