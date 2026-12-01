package dev.nightjar.mast.detection.runtime.checkpoint

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import dev.nightjar.mast.detection.runtime.compile.CompiledKotlin

/**
 * A Kotlin analyzer that keeps long-lived history apart from its machine state.
 *
 * The machine state is what an analyzer needs to continue a step in progress: windows, open visits,
 * waiting candidates, times on the elapsed clock. A checkpoint holds it, and it is dropped after a
 * restart of the phone, after 10 minutes, or when the lane overflows: it never continues over
 * events that were not seen.
 *
 * The history is what the analyzer learned over days: the places of a phone, the hashes of a SIM,
 * the modem build. It holds no time on the elapsed clock, so it stays valid after a restart of the
 * phone. The checkpointer saves it next to the checkpoint and gives it back when the checkpoint is
 * not restored.
 */
interface HistoryAnalyzer {
    /**
     * The version of the history bytes. History of another version is not read. Raise it only when
     * an old history cannot be read by the new code.
     */
    val historyVersion: Int

    /**
     * The history in [state], as bytes that [importHistory] reads, or null when the state holds no
     * history (a state that is new, empty or that does not parse). Never throws.
     */
    fun exportHistory(state: ByteArray): ByteArray?

    /**
     * A full analyzer state that holds [history] and an empty machine state, or null when [history]
     * does not parse or holds nothing. Never throws.
     */
    fun importHistory(history: ByteArray): ByteArray?
}

/** The history analyzers among [analyzers], by analyzer ID. */
fun historyAnalyzersOf(analyzers: Collection<CompiledAnalyzer>): Map<String, HistoryAnalyzer> {
    val found = LinkedHashMap<String, HistoryAnalyzer>()
    for (compiled in analyzers) {
        if (compiled !is CompiledKotlin) continue
        val analyzer: Analyzer = compiled.analyzer
        if (analyzer is HistoryAnalyzer) found[compiled.descriptor.id] = analyzer
    }
    return found
}

/**
 * One saved history: the history of one analyzer on one lane.
 *
 * @property analyzerId the descriptor ID.
 * @property simIndex the lane: the SIM index, or -1 for the device lane.
 * @property historyVersion [HistoryAnalyzer.historyVersion] of the analyzer that made it.
 * @property payload the [HistoryAnalyzer.exportHistory] bytes.
 * @property updatedMs the wall-clock time of the save, for display only.
 */
class HistoryRecord(
    val analyzerId: String,
    val simIndex: Int,
    val historyVersion: Int,
    val payload: ByteArray,
    val updatedMs: Long,
) {
    override fun equals(other: Any?): Boolean = this === other ||
        (
            other is HistoryRecord &&
                analyzerId == other.analyzerId &&
                simIndex == other.simIndex &&
                historyVersion == other.historyVersion &&
                payload.contentEquals(other.payload) &&
                updatedMs == other.updatedMs
            )

    override fun hashCode(): Int {
        var result = analyzerId.hashCode()
        result = 31 * result + simIndex
        result = 31 * result + historyVersion
        result = 31 * result + payload.contentHashCode()
        result = 31 * result + updatedMs.hashCode()
        return result
    }

    override fun toString(): String = "HistoryRecord($analyzerId, sim=$simIndex, v$historyVersion, ${payload.size} bytes)"
}

/**
 * Where history is kept. The app implements this port with the store's analyzer history table.
 * Calls may throw. The checkpointer catches the failure, counts it and writes the same history
 * again at the next save.
 */
interface HistoryStore {
    /** Inserts each record, or replaces the record with the same analyzer ID and lane. */
    suspend fun write(records: List<HistoryRecord>)

    /**
     * Every record of the lane [simIndex] that the store can read. A row the store cannot read
     * (too large, damaged) is not returned: the store removes it and may count it in its own log.
     */
    suspend fun read(simIndex: Int): List<HistoryRecord>

    /** Removes the record of [analyzerId] on lane [simIndex]. Does nothing when there is none. */
    suspend fun delete(analyzerId: String, simIndex: Int)
}

/** Why a saved history was not used or not saved. */
enum class HistoryDrop {
    /** No active analyzer keeps history under this ID. */
    UNKNOWN_ANALYZER,

    /** The history was made by another [HistoryAnalyzer.historyVersion]. */
    OTHER_VERSION,

    /** The bytes do not parse, or hold no history. The row is removed. */
    UNREADABLE,

    /** The bytes are larger than [MAX_HISTORY_BYTES]. The row is removed, or is not written. */
    TOO_LARGE,

    /** The store could not be read. The lane starts with no history. */
    STORE_FAILED,
}

/**
 * A history that was dropped, for the log of the app. It holds no identifiers: the analyzer ID, the
 * lane and the reason.
 */
data class HistoryDropReport(val analyzerId: String?, val simIndex: Int, val reason: HistoryDrop, val bytes: Int = 0)

/** The most bytes of one history: 64 KiB. The store has the same limit. */
const val MAX_HISTORY_BYTES: Int = 64 * 1024
