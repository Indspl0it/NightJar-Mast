package dev.nightjar.mast.baseline.stats

import dev.nightjar.mast.dal.api.model.Plmn

/**
 * The key of one learned baseline.
 *
 * @property iccidHash The keyed hash of the SIM card identifier, as the store writes it. The raw
 *   card identifier never enters the baseline engine.
 * @property operatorPlmn The network that served the SIM.
 * @property metric The metric and its qualifier.
 * @property clusterKey The tower cluster key that the correlation tower clusterer gives for the
 *   serving cell (`TowerClusterer.clusterOf`), for example `lte:001-01:enb:1`. The baseline engine
 *   never makes its own cluster keys: the caller passes the clusterer value as it is. Null means
 *   that the baseline covers the whole operator. A cell without a cluster (the clusterer gives
 *   null) must use the operator-wide key, so unknown never joins a known cluster.
 */
data class BaselineKey(
    val iccidHash: String,
    val operatorPlmn: Plmn,
    val metric: MetricId,
    val clusterKey: String? = null,
) {
    init {
        require(iccidHash.length in 1..MAX_HASH_LENGTH) {
            "An ICCID hash has 1 to $MAX_HASH_LENGTH characters: ${iccidHash.length}"
        }
        require(iccidHash.all { it.isHashChar() }) { "An ICCID hash holds only letters, digits, '-' and '_'." }
        if (clusterKey != null) {
            require(clusterKey.length in 1..MAX_CLUSTER_KEY_LENGTH) {
                "A cluster key has 1 to $MAX_CLUSTER_KEY_LENGTH characters: ${clusterKey.length}"
            }
            require(clusterKey.all { it in '!'..'~' }) { "A cluster key holds only visible ASCII characters." }
        }
    }

    /** Returns true when this key is about the SIM card with the hash [hash]. */
    fun isForSim(hash: String): Boolean = iccidHash == hash

    override fun toString(): String =
        // The hash is shortened so that a log line never holds the full SIM identifier hash.
        "BaselineKey(sim=…${iccidHash.takeLast(SHOWN_HASH_CHARS)}, plmn=$operatorPlmn, metric=$metric, cluster=$clusterKey)"

    companion object {
        /** The longest ICCID hash. */
        const val MAX_HASH_LENGTH: Int = 128

        /** The longest cluster key. */
        const val MAX_CLUSTER_KEY_LENGTH: Int = 128

        private const val SHOWN_HASH_CHARS = 4

        private fun Char.isHashChar(): Boolean =
            this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '-' || this == '_'
    }
}
