package dev.nightjar.mast.baseline.store

/**
 * One saved bin of one baseline key, as the store keeps it.
 *
 * It maps one to one to a row of the `baselines` table: the app resolves [iccidHash] to the SIM
 * row id and writes [stats] into the stats blob.
 *
 * @property iccidHash The keyed hash of the SIM card identifier. The raw identifier never gets here.
 * @property plmn The network as MCC-MNC text, for example "001-01".
 * @property metric The metric text key, for example "si_rereads_per_hour" or "rejects_per_hour:identity".
 * @property areaKey The tower cluster key. Empty means the whole operator.
 * @property bin The weekday and hour bin 0 to 167, or -1 for a bin that covers the full week.
 * @property learningState [LEARNING] or [READY] when the bin was saved.
 * @property learningDays The days of data that the key held when the bin was saved.
 * @property updatedMs When the bin was saved, in UTC epoch milliseconds.
 */
class StoredBin(
    val iccidHash: String,
    val plmn: String,
    val metric: String,
    val areaKey: String,
    val bin: Int,
    stats: ByteArray,
    val learningState: String,
    val learningDays: Int,
    val updatedMs: Long,
) {
    private val bytes: ByteArray = stats.copyOf()

    /** A copy of the encoded bin. */
    val stats: ByteArray get() = bytes.copyOf()

    override fun equals(other: Any?): Boolean =
        other is StoredBin &&
            other.iccidHash == iccidHash &&
            other.plmn == plmn &&
            other.metric == metric &&
            other.areaKey == areaKey &&
            other.bin == bin &&
            other.bytes.contentEquals(bytes) &&
            other.learningState == learningState &&
            other.learningDays == learningDays &&
            other.updatedMs == updatedMs

    override fun hashCode(): Int {
        var h = iccidHash.hashCode()
        h = h * HASH_PRIME + plmn.hashCode()
        h = h * HASH_PRIME + metric.hashCode()
        h = h * HASH_PRIME + areaKey.hashCode()
        h = h * HASH_PRIME + bin
        h = h * HASH_PRIME + bytes.contentHashCode()
        return h
    }

    // The hash is shortened so that a log line never holds the full SIM identifier hash.
    override fun toString(): String =
        "StoredBin(sim=…${iccidHash.takeLast(SHOWN_HASH_CHARS)}, plmn=$plmn, metric=$metric, " +
            "area=$areaKey, bin=$bin, bytes=${bytes.size}, state=$learningState, days=$learningDays)"

    companion object {
        /** The learning state of a key with fewer days of data than the learning period. */
        const val LEARNING: String = "learning"

        /** The learning state of a key with enough days of data. */
        const val READY: String = "ready"

        private const val HASH_PRIME = 31
        private const val SHOWN_HASH_CHARS = 4
    }
}

/**
 * The address of one saved bin of one SIM: the row key of the `baselines` table without the SIM.
 *
 * @property plmn The network as MCC-MNC text.
 * @property metric The metric text key.
 * @property areaKey The tower cluster key. Empty means the whole operator.
 * @property bin The weekday and hour bin 0 to 167, or -1 for a bin that covers the full week.
 */
data class StoredBinRef(val plmn: String, val metric: String, val areaKey: String, val bin: Int)

/**
 * Thrown by [BaselinePersistence.upsert] when some bins name a SIM that has no SIM row yet. Every
 * other bin of the call is committed. The store keeps the bins of [missingSims] waiting and writes
 * only those again at the next save.
 *
 * @property missingSims The hashes of the SIMs with no row.
 */
class MissingSimRowsException(val missingSims: Set<String>) :
    IllegalStateException("${missingSims.size} SIMs have no SIM row yet; their baseline bins are written at a later save.")

/**
 * Where the baseline store keeps its bins. The app implements it on the `baselines` table.
 *
 * Every function either completes in full or throws. A throw means that nothing changed, with one
 * exception: [MissingSimRowsException] from [upsert] commits the bins of the SIMs that have a row.
 * Durability: a call that returns has committed its change. The change survives a process kill.
 * It survives a power loss as far as the database commit is durable. The store never trusts a
 * row that it cannot decode: each bin carries its own checksum.
 */
interface BaselinePersistence {
    /**
     * Inserts each bin, or replaces the bin with the same (SIM, network, metric, area, bin), in one
     * transaction. When some bins name a SIM with no SIM row, it commits the others and then throws
     * [MissingSimRowsException].
     */
    suspend fun upsert(bins: List<StoredBin>)

    /** Returns every saved bin of the SIM with the hash [iccidHash], on all networks. */
    suspend fun load(iccidHash: String): List<StoredBin>

    /**
     * Returns the saved bins of the SIM with the hash [iccidHash] at the addresses [refs]. An
     * address with no saved bin gives nothing. The store calls it for a few bins at a time: the
     * changed bins of a key that came back after an eviction, or the bins of an import.
     *
     * The default reads every bin of the SIM and keeps the asked ones. An implementation on a
     * table with a row key overrides it with point reads.
     */
    suspend fun loadBins(iccidHash: String, refs: Collection<StoredBinRef>): List<StoredBin> {
        if (refs.isEmpty()) return emptyList()
        val wanted = refs.toHashSet()
        return load(iccidHash).filter { StoredBinRef(it.plmn, it.metric, it.areaKey, it.bin) in wanted }
    }

    /** Deletes every saved bin of the SIM with the hash [iccidHash]. Returns the number deleted. */
    suspend fun deleteSim(iccidHash: String): Int

    /** Returns, for each SIM hash that has saved bins, the latest [StoredBin.updatedMs]. */
    suspend fun lastUpdates(): Map<String, Long>
}
