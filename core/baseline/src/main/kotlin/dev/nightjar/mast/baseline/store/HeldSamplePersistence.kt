package dev.nightjar.mast.baseline.store

/**
 * One held sample as the store keeps it. The `baseline_held` table holds one row for each.
 *
 * The three numbers depend on [kind]:
 * - [KIND_COUNT]: [a] is the time of the sample, [b] is the amount, [c] is 0.
 * - [KIND_TRIALS]: [a] is the time of the sample, [b] is the successes, [c] is the trials.
 * - [KIND_EXPOSURE]: [a] is the start of the observed time, [b] is the end, [c] is 0.
 *
 * @property id The row ID. It is unique among the rows that exist now.
 * @property iccidHash The keyed hash of the SIM card identifier. The raw identifier never gets here.
 * @property plmn The network as MCC-MNC text, for example "001-01".
 * @property metric The metric text key, for example "rejects_per_hour:cause_5".
 * @property cluster The tower cluster key, or null for a baseline that covers the whole operator.
 * @property tainted True when an incident that covered the sample closed with a verdict other than
 *   information. The sample is discarded when its last incident closes.
 * @property waitingFor The IDs of the incidents on the SIM that must still close.
 */
class HeldRow(
    val id: Long,
    val iccidHash: String,
    val kind: Int,
    val plmn: String,
    val metric: String,
    val cluster: String?,
    val a: Long,
    val b: Long,
    val c: Long,
    val tainted: Boolean,
    val waitingFor: List<Long>,
) {
    // The hash is shortened so that a log line never holds the full SIM identifier hash.
    override fun toString(): String =
        "HeldRow(id=$id, sim=…${iccidHash.takeLast(SHOWN_HASH_CHARS)}, kind=$kind, metric=$metric, " +
            "tainted=$tainted, waiting=${waitingFor.size})"

    companion object {
        /** A count or amount sample. */
        const val KIND_COUNT: Int = 0

        /** A ratio sample. */
        const val KIND_TRIALS: Int = 1

        /** Observed time of a count metric. */
        const val KIND_EXPOSURE: Int = 2

        private const val SHOWN_HASH_CHARS = 4
    }
}

/**
 * Where the baseline store keeps the samples that it holds aside during open incidents, so that a
 * process kill loses none of them. The app implements it on the `baseline_held` table.
 *
 * Every function either completes in full or throws. A throw means that nothing changed. A call
 * that returns has committed its change, which survives a process kill.
 */
interface HeldSamplePersistence {
    /**
     * Deletes the rows with the IDs [deleteIds], then inserts each row of [upserts] or replaces the
     * row with the same ID, in one transaction. An ID that has no row is not an error.
     */
    suspend fun apply(deleteIds: Collection<Long>, upserts: List<HeldRow>)

    /** Returns every saved row, in ID order. */
    suspend fun loadAll(): List<HeldRow>
}

/**
 * The changes of the held samples since the last save that worked, as the gate hands them out.
 *
 * @property upserts The rows to write: samples that are new or changed.
 * @property deleteIds The IDs of the rows to delete: samples that left the queue.
 */
internal class HeldChanges(
    val upserts: List<HeldRow>,
    val deleteIds: Set<Long>,
    internal val versions: Map<Long, Int>,
) {
    /** True when there is nothing to write. */
    val isEmpty: Boolean get() = upserts.isEmpty() && deleteIds.isEmpty()
}
